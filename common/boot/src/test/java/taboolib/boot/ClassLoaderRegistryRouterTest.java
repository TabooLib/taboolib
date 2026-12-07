package taboolib.boot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ClassLoaderRegistryRouterTest {

    @TempDir
    Path tempDir;

    @Test
    void sharedRegistrySharesIdentityAcrossClassLoadersAndSupportsReentrantHolderLeases() throws Exception {
        File sharedJar = tempDir.resolve("shared-counter.jar").toFile();
        Files.write(sharedJar.toPath(), BootTestKit.buildJar(
                tempDir,
                "shared.Counter",
                "package shared; public class Counter { public static int N = 0; public static int inc() { return ++N; } }",
                null
        ));

        URL classes = ClassLoaderRegistry.class.getProtectionDomain().getCodeSource().getLocation();
        String realmId = "cross-cl-" + System.nanoTime();

        try (URLClassLoader clA = new BootTestKit.ChildFirstLoader(new URL[]{classes}, ClassLoader.getSystemClassLoader());
             URLClassLoader clB = new BootTestKit.ChildFirstLoader(new URL[]{classes}, ClassLoader.getSystemClassLoader())) {
            Class<?> regA = clA.loadClass(ClassLoaderRegistry.class.getName());
            Class<?> leaseClsA = clA.loadClass(ClassLoaderRegistry.Lease.class.getName());
            Class<?> regB = clB.loadClass(ClassLoaderRegistry.class.getName());
            Class<?> leaseClsB = clB.loadClass(ClassLoaderRegistry.Lease.class.getName());
            assertNotSame(regA, regB);

            AutoCloseable leaseA1 = (AutoCloseable) regA.getMethod("acquire", String.class, ClassLoader.class, String.class)
                    .invoke(null, realmId, ClassLoader.getSystemClassLoader(), "plugin-A");
            AutoCloseable leaseA2 = (AutoCloseable) regA.getMethod("acquire", String.class, ClassLoader.class, String.class)
                    .invoke(null, realmId, ClassLoader.getSystemClassLoader(), "plugin-A");
            AutoCloseable leaseB = (AutoCloseable) regB.getMethod("acquire", String.class, ClassLoader.class, String.class)
                    .invoke(null, realmId, ClassLoader.getSystemClassLoader(), "plugin-B");

            assertEquals(2, leaseClsA.getMethod("holderCount").invoke(leaseA1));

            URLClassLoader loaderA = (URLClassLoader) leaseClsA.getMethod("loader").invoke(leaseA1);
            URLClassLoader loaderB = (URLClassLoader) leaseClsB.getMethod("loader").invoke(leaseB);
            assertSame(loaderA, loaderB);
            assertEquals(realmId, ClassLoaderRegistry.findId(loaderA));
            assertNull(ClassLoaderRegistry.findId(ClassLoader.getSystemClassLoader()));

            try (ClassLoaderRegistry.Lease existing = ClassLoaderRegistry.acquireExisting(realmId, "plugin-probe")) {
                assertNotNull(existing);
                assertSame(loaderA, existing.loader());
                assertEquals(3, existing.holderCount());
            }
            assertEquals(2, leaseClsA.getMethod("holderCount").invoke(leaseA1));

            assertTrue((Boolean) leaseClsA.getMethod("addJar", File.class).invoke(leaseA1, sharedJar));
            assertFalse((Boolean) leaseClsB.getMethod("addJar", File.class).invoke(leaseB, sharedJar));

            Class<?> cA = loaderA.loadClass("shared.Counter");
            Class<?> cB = loaderB.loadClass("shared.Counter");
            assertSame(cA, cB);
            assertEquals(1, cA.getMethod("inc").invoke(null));
            assertEquals(2, cB.getMethod("inc").invoke(null));

            // 同 holder 重入 2 次：释放 1 次仍保留 plugin-A
            leaseA1.close();
            leaseA1.close(); // 幂等
            assertEquals(2, leaseClsA.getMethod("holderCount").invoke(leaseA2));
            leaseA2.close();
            assertEquals(1, leaseClsB.getMethod("holderCount").invoke(leaseB));

            // 最后一个持有者 B 关闭后自动关闭底层加载器：acquireExisting 不会复活旧条目，再 acquire 得到全新加载器
            leaseB.close();
            assertNull(ClassLoaderRegistry.findId(loaderA));
            assertNull(ClassLoaderRegistry.acquireExisting(realmId, "plugin-probe"));
            ClassLoaderRegistry.Lease fresh = ClassLoaderRegistry.acquire(realmId, ClassLoader.getSystemClassLoader(), "plugin-C");
            assertNotSame(loaderA, fresh.loader());
            fresh.close();
            // 已释放租约拒绝继续挂载，不再静默写入已关闭的加载器
            assertThrows(IllegalStateException.class, () -> fresh.addJar(sharedJar));
        }
    }

    @Test
    void forceCloseAllMarksRecordsClosedSoLeftoverLeasesFailFast() throws Exception {
        String prefix = "force-close-" + System.nanoTime() + ":";
        ClassLoaderRegistry.Lease a = ClassLoaderRegistry.acquire(prefix + "a", ClassLoader.getSystemClassLoader(), "plugin-A");
        ClassLoaderRegistry.Lease b = ClassLoaderRegistry.acquire(prefix + "b", ClassLoader.getSystemClassLoader(), "plugin-B");
        try (ClassLoaderRegistry.Lease other = ClassLoaderRegistry.acquire("keep-" + prefix, ClassLoader.getSystemClassLoader(), "plugin-C")) {
            assertEquals(2, ClassLoaderRegistry.forceCloseAll(prefix));
            assertEquals(0, ClassLoaderRegistry.forceCloseAll(prefix));
            assertNull(ClassLoaderRegistry.acquireExisting(prefix + "a", "probe"));
            assertNotNull(ClassLoaderRegistry.acquireExisting("keep-" + prefix, "probe"));
            File jar = tempDir.resolve("leftover.jar").toFile();
            assertThrows(IllegalStateException.class, () -> a.addJar(jar));
            // 残留租约的 close 仍幂等且不抛异常
            a.close();
            b.close();
            assertTrue(other.addJar(jar));
        }
    }

    @Test
    void pinAllKeepsMatchingEntriesAliveAcrossLastHolderReleaseAndReleasesIdempotently() throws Exception {
        String prefix = "pin-all-" + System.nanoTime() + ":";
        ClassLoaderRegistry.Lease a = ClassLoaderRegistry.acquire(prefix + "a", ClassLoader.getSystemClassLoader(), "plugin-A");
        ClassLoaderRegistry.Lease other = ClassLoaderRegistry.acquire("other-" + prefix, ClassLoader.getSystemClassLoader(), "plugin-B");
        URLClassLoader origLoaderA = a.loader();
        try {
            AutoCloseable pin = ClassLoaderRegistry.pinAll(prefix, "hot-reload");
            assertEquals(2, a.holderCount());
            assertEquals(1, other.holderCount());

            // 模拟最后一个业务插件卸载，pin 期间共享类加载器必须继续存活
            a.close();
            try (ClassLoaderRegistry.Lease reacquired = ClassLoaderRegistry.acquireExisting(prefix + "a", "plugin-A-v2")) {
                assertNotNull(reacquired);
                assertSame(origLoaderA, reacquired.loader());
                assertEquals(2, reacquired.holderCount());
            }

            // 幂等释放 pin 后，已无其他持有者的条目自动关闭
            pin.close();
            pin.close();
            assertNull(ClassLoaderRegistry.acquireExisting(prefix + "a", "probe"));
            assertEquals(1, other.holderCount());
        } finally {
            other.close();
        }
    }

    @Test
    void firstPluginCreatesSharedEntryClosesLeaseAndIsGcCollectedWhileSecondDiscoversAllSpi() throws Exception {
        File spiApiJar = tempDir.resolve("spi-api.jar").toFile();
        Files.write(spiApiJar.toPath(), BootTestKit.buildJar(
                tempDir, "acme.spi.Greeting", "package acme.spi; public interface Greeting { String id(); }", null));

        File sharedImplJar = tempDir.resolve("spi-shared.jar").toFile();
        Files.write(sharedImplJar.toPath(), BootTestKit.buildJar(
                tempDir,
                "acme.shared.SharedGreeting",
                "package acme.shared; public class SharedGreeting implements acme.spi.Greeting { public String id() { return \"shared\"; } }",
                Collections.singletonMap("META-INF/services/acme.spi.Greeting", "acme.shared.SharedGreeting\n"),
                spiApiJar));

        File privImplJar = tempDir.resolve("spi-priv.jar").toFile();
        Files.write(privImplJar.toPath(), BootTestKit.buildJar(
                tempDir,
                "acme.priv.PrivGreeting",
                "package acme.priv; public class PrivGreeting implements acme.spi.Greeting { public String id() { return \"priv\"; } }",
                Collections.singletonMap("META-INF/services/acme.spi.Greeting", "acme.priv.PrivGreeting\n"),
                spiApiJar));

        File origImplJar = tempDir.resolve("spi-orig.jar").toFile();
        Files.write(origImplJar.toPath(), BootTestKit.buildJar(
                tempDir,
                "acme.orig.OrigGreeting",
                "package acme.orig; public class OrigGreeting implements acme.spi.Greeting { public String id() { return \"orig\"; } }",
                Collections.singletonMap("META-INF/services/acme.spi.Greeting", "acme.orig.OrigGreeting\n"),
                spiApiJar));

        File pluginAJar = tempDir.resolve("plugin-a.jar").toFile();
        URL bootClasses = ClassLoaderRegistry.class.getProtectionDomain().getCodeSource().getLocation();
        Files.write(pluginAJar.toPath(), BootTestKit.buildJar(
                tempDir,
                "plugina.Boot",
                "package plugina; import taboolib.boot.*; import java.io.File; import java.util.Collections;\n"
                        + "public class Boot {\n"
                        + "  public static AutoCloseable[] start(String realmId, ClassLoader serverCl, File jar) throws Exception {\n"
                        + "    ClassLoaderRegistry.Lease r = ClassLoaderRegistry.acquire(realmId, serverCl, \"plugin-A\");\n"
                        + "    r.addJar(jar);\n"
                        + "    ClassLoaderRouter.Handle g = ClassLoaderRouter.attach(Boot.class.getClassLoader(), Collections.singletonList(ClassLoaderRouter.Route.of(\"acme.shared.\", r)));\n"
                        + "    if (Boot.class.getClassLoader().loadClass(\"acme.shared.SharedGreeting\") == null) throw new AssertionError();\n"
                        + "    return new AutoCloseable[]{g, r};\n"
                        + "  }\n"
                        + "}\n",
                null,
                new File(bootClasses.toURI())));

        String realmId = "first-plugin-realm-" + System.nanoTime();
        try (URLClassLoader serverCl = new URLClassLoader(new URL[]{spiApiJar.toURI().toURL()}, ClassLoader.getSystemClassLoader());
             URLClassLoader origLib = new URLClassLoader(new URL[]{origImplJar.toURI().toURL()}, serverCl)) {

            ClassLoaderRegistry.Lease[] holderB = new ClassLoaderRegistry.Lease[1];
            WeakReference<ClassLoader> weakPluginA = mountAAndHandOverToB(
                    realmId, serverCl, pluginAJar, bootClasses, sharedImplJar, holderB);
            ClassLoaderRegistry.Lease realmB = holderB[0];
            assertNotNull(realmB);
            assertEquals(1, realmB.holderCount());

            for (int i = 0; i < 40 && weakPluginA.get() != null; i++) {
                System.gc();
                Thread.sleep(25);
            }
            assertNull(weakPluginA.get(), "First plugin ClassLoader must be GC'd after closing its ClassLoaderRegistry lease");

            try (ClassLoaderRegistry.Lease privRealm = ClassLoaderRegistry.isolated(serverCl)) {
                privRealm.addJar(privImplJar);
                BootTestKit.FakeBukkitPluginLoader pluginB = new BootTestKit.FakeBukkitPluginLoader(origLib, serverCl);
                List<ClassLoaderRouter.Route> routes = Arrays.asList(
                        ClassLoaderRouter.Route.of("acme.shared.", realmB),
                        ClassLoaderRouter.Route.of("acme.priv.", privRealm)
                );

                ClassLoaderRouter.Handle g1 = ClassLoaderRouter.attach(pluginB, routes);
                assertThrows(ClassNotFoundException.class, () -> pluginB.loadClass("acme.shared.Missing"));

                Class<?> spiClass = serverCl.loadClass("acme.spi.Greeting");
                assertEquals(new LinkedHashSet<>(Arrays.asList("shared", "priv", "orig")), collectSpiIds(spiClass, pluginB));

                // 重复 attach 拆包 + 旧句柄身份校验不误覆盖
                ClassLoaderRouter.Handle g2 = ClassLoaderRouter.attach(pluginB, routes);
                assertSame(origLib, g2.original);
                g1.close();
                g1.close();
                assertSame(g2.router, pluginB.getLibraryLoader());
                g2.close();
                assertSame(origLib, pluginB.getLibraryLoader());

                // 降级 parent 桥接同样支持多源 SPI 与还原
                try (URLClassLoader plain = new URLClassLoader(new URL[0], origLib)) {
                    ClassLoaderRouter.Handle gp = ClassLoaderRouter.attach(plain, routes);
                    assertEquals(new LinkedHashSet<>(Arrays.asList("shared", "priv", "orig")), collectSpiIds(spiClass, plain));
                    gp.close();
                    gp.close();
                    assertSame(origLib, plain.getParent());
                }
            } finally {
                realmB.close();
            }
        }
    }

    @Test
    void routerExactClassLongestPrefixWildcardFallbackAndResourceMerging() throws Exception {
        File jarA = tempDir.resolve("a.jar").toFile();
        File jarB = tempDir.resolve("b.jar").toFile();
        File jarOrig = tempDir.resolve("orig.jar").toFile();

        Files.write(jarA.toPath(), BootTestKit.buildJar(
                tempDir, "acme.core.Service", "package acme.core; public class Service {}",
                Collections.singletonMap("acme/core/data.txt", "from-a")));
        Files.write(jarB.toPath(), BootTestKit.buildJar(
                tempDir, "acme.core.sub.Exact", "package acme.core.sub; public class Exact {}",
                Collections.singletonMap("acme/core/data.txt", "from-b")));
        Files.write(jarOrig.toPath(), BootTestKit.buildJar(
                tempDir, "other.Orig", "package other; public class Orig {}",
                Collections.singletonMap("acme/core/data.txt", "from-orig")));

        try (ClassLoaderRegistry.Lease realmA = ClassLoaderRegistry.isolated(null);
             ClassLoaderRegistry.Lease realmB = ClassLoaderRegistry.isolated(null);
             URLClassLoader origLib = new URLClassLoader(new URL[]{jarOrig.toURI().toURL()}, null)) {
            realmA.addJar(jarA);
            realmB.addJar(jarB);

            BootTestKit.FakeBukkitPluginLoader plugin = new BootTestKit.FakeBukkitPluginLoader(origLib, ClassLoader.getSystemClassLoader());
            List<ClassLoaderRouter.Route> routes = Arrays.asList(
                    ClassLoaderRouter.Route.of("acme.core.", realmA.loader()), // 直接传 ClassLoader 构造路由
                    ClassLoaderRouter.Route.of("acme.core.sub.Exact", realmB),
                    ClassLoaderRouter.Route.of("", realmB) // 通配路由未命中时应允许继续回退 original
            );
            try (ClassLoaderRouter.Handle graft = ClassLoaderRouter.attach(plugin, routes)) {
                assertSame(realmA.loader().loadClass("acme.core.Service"), plugin.loadClass("acme.core.Service"));
                assertSame(realmB.loader().loadClass("acme.core.sub.Exact"), Class.forName("acme.core.sub.Exact", true, graft.router));
                assertSame(origLib.loadClass("other.Orig"), plugin.loadClass("other.Orig"));
                assertThrows(ClassNotFoundException.class, () -> plugin.loadClass("acme.core.Missing"));
                assertThrows(ClassNotFoundException.class, () -> plugin.loadClass("totally.Missing"));

                // getResource & getResources 合并（包含匹配路由、SPI 路径与 original）
                assertNotNull(plugin.getResource("acme/core/data.txt"));
                assertNull(plugin.getResource("nonexistent/file.txt"));
                assertNull(graft.router.getResource("META-INF/services/nonexistent.Spi"));
                Enumeration<URL> urls = plugin.getResources("acme/core/data.txt");
                int count = 0;
                while (urls.hasMoreElements()) {
                    urls.nextElement();
                    count++;
                }
                assertEquals(3, count, "All 3 matching sources (realmA, realmB via wildcard, origLib) must be returned");
            }
            assertSame(origLib, plugin.getLibraryLoader());

            // original == null 时路由未命中也应安全返回 null / empty / CNFE
            BootTestKit.FakeBukkitPluginLoader nullOrig = new BootTestKit.FakeBukkitPluginLoader(null, null);
            try (ClassLoaderRouter.Handle gNull = ClassLoaderRouter.attach(nullOrig, Collections.singletonList(ClassLoaderRouter.Route.of("acme.core.", realmA)))) {
                assertThrows(ClassNotFoundException.class, () -> gNull.router.loadClass("other.Absent"));
                assertNull(gNull.router.getResource("other/absent.txt"));
                assertFalse(gNull.router.getResources("other/absent.txt").hasMoreElements());
            }
            assertNull(nullOrig.getLibraryLoader());

            // 静态 ClassLoaderBridge.addUrl(URLClassLoader, URL) 可向任意外部 URLClassLoader 追加 URL
            try (URLClassLoader external = new URLClassLoader(new URL[0], null)) {
                ClassLoaderBridge.addUrl(external, jarA.toURI().toURL());
                assertNotNull(external.loadClass("acme.core.Service"));
            }
        }
    }

    private WeakReference<ClassLoader> mountAAndHandOverToB(
            String realmId, ClassLoader serverCl, File pluginAJar, URL bootClasses, File sharedJar, ClassLoaderRegistry.Lease[] outB) throws Exception {
        BootTestKit.FakeBukkitPluginLoader pluginA = new BootTestKit.FakeBukkitPluginLoader(
                null, serverCl, new URL[]{pluginAJar.toURI().toURL(), bootClasses});
        Class<?> bootClass = pluginA.loadClass("plugina.Boot");
        AutoCloseable[] handles = (AutoCloseable[]) bootClass
                .getMethod("start", String.class, ClassLoader.class, File.class)
                .invoke(null, realmId, serverCl, sharedJar);

        outB[0] = ClassLoaderRegistry.acquire(realmId, serverCl, "plugin-B");
        assertEquals(2, outB[0].holderCount());

        for (AutoCloseable c : handles) {
            c.close();
            c.close();
        }
        pluginA.close();
        return new WeakReference<>(pluginA);
    }

    private static Set<String> collectSpiIds(Class<?> spiClass, ClassLoader loader) throws Exception {
        Set<String> ids = new LinkedHashSet<>();
        for (Object impl : ServiceLoader.load(spiClass, loader)) {
            ids.add((String) spiClass.getMethod("id").invoke(impl));
        }
        return ids;
    }
}

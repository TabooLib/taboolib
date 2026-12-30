package taboolib.boot;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import taboolib.boot.MavenRepository.Artifact;
import taboolib.loader.ModuleLoader;
import taboolib.loader.RuntimeLoader;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link Launcher} 端到端与边界验证：
 * 1. {@code :common:boot} 产物仅含 {@code taboolib/boot/*}；
 * 2. 真实 HTTP 拉取全服共享 {@code :common:common-core}（Pre-scan 自动选用同系列最高版本）进入 {@link ClassLoaderRegistry}，且 CoreLayer 复用已落盘产物（0 二次 HTTP）；
 * 3. 双独立隔离插件共享同一 {@code :common:common-core}（0 二次 HTTP）与同一 CoreLayer 类定义；
 * 4. 首插件 A 卸载后其 {@code PluginClassLoader} 确定性被 GC 回收，插件 B 持续运行，最后插件 B 卸载释放共享层；
 * 5. Pre-scan 同版本 {@code +bN} / {@code build=} 仲裁与跨系列/非 shared 模式忽略；
 * 6. 显式 {@code core-jar} 零 HTTP 直载、{@code env.properties} 覆盖优先级与 {@link Launcher.Handle#close()} 幂等性；
 * 7. 缺失清单、非法 {@code core-jar} 与装载器异常时自动回滚释放 {@link ClassLoaderRegistry.Lease} 租约，零泄漏。
 */
public class LauncherTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        RuntimeLoader.resetForTesting();
    }

    @Test
    void testBootJarContainsOnlyTabooLibBootClasses() throws Exception {
        File bootJar = new File(System.getProperty("taboolib.test.bootJar"));
        assertTrue(bootJar.isFile(), "boot jar must exist: " + bootJar);

        int launcherClasses = 0;
        int coreClasses = 0;
        try (JarFile jf = new JarFile(bootJar)) {
            Enumeration<JarEntry> entries = jf.entries();
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                if (!e.isDirectory() && e.getName().endsWith(".class")) {
                    assertTrue(e.getName().startsWith("taboolib/boot/"), "Unexpected class in :common:boot: " + e.getName());
                    if (e.getName().startsWith("taboolib/boot/Launcher")) {
                        launcherClasses++;
                    } else {
                        coreClasses++;
                    }
                }
            }
        }
        assertEquals(2, launcherClasses, ":boot must contain only Launcher and Launcher$Handle");
        assertTrue(coreClasses >= 7, ":boot must include Artifact, MavenRepository, ClassLoaderBridge, ClassLoaderRegistry, ClassLoaderRouter, Environment, PluginManifest");
    }

    @Test
    void testRealHttpFetchSharedLoaderDualPluginSharingAndFirstPluginGc() throws Exception {
        File coreShadowJar = new File(System.getProperty("taboolib.test.coreJar"));
        assertTrue(coreShadowJar.isFile(), "common-core shadowJar must exist: " + coreShadowJar);

        byte[] coreWithFakeKernel = augmentJar(
                coreShadowJar,
                "taboolib/common/FakeKernel.java",
                "package taboolib.common; public final class FakeKernel { public static String ping(String id) { return \"pong:\" + id; } }"
        );
        byte[] coreEmptyBytes = buildEmptyJar("core.txt", "ok");
        byte[] depEmptyBytes = buildEmptyJar("dep.txt", "ok");

        AtomicInteger coreHits = new AtomicInteger();
        Map<String, byte[]> repoFiles = new LinkedHashMap<>();
        registerCoreAndDeps(repoFiles, "6.5.2", coreWithFakeKernel, coreEmptyBytes, depEmptyBytes);

        HttpServer server = startRepoServer(repoFiles, path -> {
            if (path.endsWith("/common-core-6.5.2.jar")) {
                coreHits.incrementAndGet();
            }
        });
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        try {
            File pluginsDir = tempDir.resolve("plugins").toFile();
            pluginsDir.mkdirs();

            File pluginAJar = buildPluginJar(new File(pluginsDir, "Alpha.jar"), "com.alpha", "Alpha", "6.5", "6.5.0", null, null);
            File pluginBJar = buildPluginJar(new File(pluginsDir, "Beta.jar"), "com.beta", "Beta", "6.5", "6.5.2", null, null);

            ClassLoader serverParent = ClassLoader.getSystemClassLoader().getParent();
            URL bootUrl = Launcher.class.getProtectionDomain().getCodeSource().getLocation();

            Map<String, String> overrides = baseOverrides(baseUrl, "libs", "cache");
            prewarmCaches(tempDir.resolve("cache").toFile(), "6.5", "6.5.2", coreWithFakeKernel, coreEmptyBytes, depEmptyBytes);

            MockPluginClassLoader clA = new MockPluginClassLoader(new URL[]{pluginAJar.toURI().toURL(), bootUrl}, serverParent);
            MockPluginClassLoader clB = new MockPluginClassLoader(new URL[]{pluginBJar.toURI().toURL(), bootUrl}, serverParent);

            Object[] resA = bootPluginInIsolatedLoader(clA, "com.alpha.AlphaPlugin", "Alpha", pluginAJar, overrides, serverParent);
            assertEquals("pong:Alpha", resA[1]);
            assertEquals(1, coreHits.get(), "First plugin must fetch :common:common-core-6.5.2 (highest via Pre-scan) exactly once for both loader and CorePool");

            Object[] resB = bootPluginInIsolatedLoader(clB, "com.beta.BetaPlugin", "Beta", pluginBJar, overrides, serverParent);
            assertEquals("pong:Beta", resB[1]);
            assertEquals(1, coreHits.get(), "Second plugin must reuse shared :common:common-core pool with 0 HTTP requests");
            assertSame(resA[2], resB[2], "Both plugins must share the exact same CorePool FakeKernel Class<?>");

            WeakReference<ClassLoader> clARef = new WeakReference<>(clA);
            ((Runnable) resA[0]).run();
            resA = null;
            clA.close();
            clA = null;

            for (int i = 0; i < 15 && clARef.get() != null; i++) {
                System.gc();
                Thread.sleep(30);
            }
            assertNull(clARef.get(), "First plugin A ClassLoader must be GC-collected after unload");

            Class<?> kernelB = (Class<?>) resB[2];
            assertEquals("pong:BetaStillAlive", kernelB.getMethod("ping", String.class).invoke(null, "BetaStillAlive"));

            ((Runnable) resB[0]).run();
            clB.close();
            assertFalse(hasSharedLoader("taboolib:loader:6_4"), "Loader pool must be removed when last plugin unloads");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void testPreScanSelectsHighestBuildAndIgnoresOtherSeriesOrNonShared() throws Exception {
        File coreShadowJar = new File(System.getProperty("taboolib.test.coreJar"));
        byte[] coreWithFakeKernel = augmentJar(
                coreShadowJar,
                "taboolib/common/FakeKernel.java",
                "package taboolib.common; public final class FakeKernel { public static String ping(String id) { return \"build:\" + id; } }"
        );
        byte[] coreEmptyBytes = buildEmptyJar("core.txt", "ok");
        byte[] depEmptyBytes = buildEmptyJar("dep.txt", "ok");

        AtomicInteger winnerHits = new AtomicInteger();
        Map<String, byte[]> repoFiles = new LinkedHashMap<>();
        String winnerVer = "6.5.1+b20";
        registerCoreAndDeps(repoFiles, winnerVer, coreWithFakeKernel, coreEmptyBytes, depEmptyBytes);

        HttpServer server = startRepoServer(repoFiles, path -> {
            if (path.endsWith("/common-core-" + winnerVer + ".jar")) {
                winnerHits.incrementAndGet();
            }
        });
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        try {
            File serverDir = tempDir.resolve("build-server").toFile();
            File pluginsDir = new File(serverDir, "plugins");
            File lightPluginsDir = new File(serverDir, "light-plugins");
            pluginsDir.mkdirs();
            lightPluginsDir.mkdirs();

            File selfJar = buildPluginJar(new File(pluginsDir, "Self.jar"), "com.self", "Self", "6.5", "6.5.1+b5", null, null);
            buildManifestOnlyJar(new File(lightPluginsDir, "WinnerLight.jar"),
                    "runtime-mode=shared\nversion=" + winnerVer + "\nbundle=minimal\nkotlin=null\nkotlin-coroutines=null\nplugin-id=WinnerLight\n");
            buildManifestOnlyJar(new File(pluginsDir, "OtherSeries.jar"),
                    "runtime-mode=shared\nseries=7.0\nversion=7.0.9\nbundle=minimal\nkotlin=null\nkotlin-coroutines=null\nplugin-id=Other\n");
            buildManifestOnlyJar(new File(pluginsDir, "LegacyMode.jar"),
                    "runtime-mode=legacy\nseries=6.5\nversion=6.5.99\nkotlin=null\nkotlin-coroutines=null\nplugin-id=Legacy\n");

            ClassLoader serverParent = ClassLoader.getSystemClassLoader().getParent();
            URL bootUrl = Launcher.class.getProtectionDomain().getCodeSource().getLocation();
            Map<String, String> overrides = baseOverrides(baseUrl, "build-libs", "build-cache");
            prewarmCaches(tempDir.resolve("build-cache").toFile(), "6.5", winnerVer, coreWithFakeKernel, coreEmptyBytes, depEmptyBytes);

            try (MockPluginClassLoader cl = new MockPluginClassLoader(new URL[]{selfJar.toURI().toURL(), bootUrl}, serverParent)) {
                Object[] res = bootPluginInIsolatedLoader(cl, "com.self.SelfPlugin", "Self", selfJar, overrides, serverParent);
                assertEquals("build:Self", res[1]);
                assertEquals(1, winnerHits.get(), "Pre-scan must pick highest +b20 build across plugins/ and light-plugins/ within same series");
                ((Runnable) res[0]).run();
            }
            assertFalse(hasSharedLoader("taboolib:loader:6_5"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void testDevManifestWinsOverAnyStableVersionWhenDevModeIsEnabled() throws Exception {
        File serverDir = tempDir.resolve("dev-preference-server").toFile();
        File pluginsDir = new File(serverDir, "plugins");
        File lightPluginsDir = new File(serverDir, "light-plugins");
        pluginsDir.mkdirs();
        lightPluginsDir.mkdirs();

        buildManifestOnlyJar(new File(pluginsDir, "Adyeshach.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0-80587aa\nbuild=3276\nplugin-id=Adyeshach\n");
        buildManifestOnlyJar(new File(lightPluginsDir, "Stable.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0-a2165ff\nbuild=3284\nplugin-id=Stable\n");
        buildManifestOnlyJar(new File(lightPluginsDir, "Dev.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0-999999-dev-local-dev\nbuild=3285\nplugin-id=Dev\n");

        Properties env = new Properties();
        env.setProperty("file-light-plugins", "light-plugins");
        env.setProperty("taboolib-dev", "true");
        PluginManifest.clearCache();
        PluginManifest.MergedManifest merged = PluginManifest.getOrScan(pluginsDir, "6.5", env);

        assertEquals("6.5.0-999999-dev-local-dev", merged.version);
        assertEquals(3285, merged.build);
        assertTrue(merged.version.endsWith("-dev"));
        assertTrue(PluginManifest.compareVersion(merged.version, merged.build, "6.5.0-80587aa", 3276) > 0,
                "The dev version must remain selectable by an older boot embedded in Adyeshach");
    }

    @Test
    void testStableManifestSelectionRemainsVersionAndBuildBasedOutsideDevMode() throws Exception {
        File serverDir = tempDir.resolve("stable-preference-server").toFile();
        File pluginsDir = new File(serverDir, "plugins");
        File lightPluginsDir = new File(serverDir, "light-plugins");
        pluginsDir.mkdirs();
        lightPluginsDir.mkdirs();

        buildManifestOnlyJar(new File(pluginsDir, "StableOld.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0-a2165ff\nbuild=3284\nplugin-id=StableOld\n");
        buildManifestOnlyJar(new File(lightPluginsDir, "Dev.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0-999999-dev-local-dev\nbuild=3285\nplugin-id=Dev\n");

        Properties env = new Properties();
        env.setProperty("file-light-plugins", "light-plugins");
        env.setProperty("taboolib-dev", "false");
        PluginManifest.clearCache();
        PluginManifest.MergedManifest merged = PluginManifest.getOrScan(pluginsDir, "6.5", env);

        assertEquals("6.5.0-a2165ff", merged.version);
        assertEquals(3284, merged.build);
    }

    @Test
    void testExplicitLoaderJarEnvPrecedenceAndIdempotentHandleClose() throws Exception {
        File coreShadowJar = new File(System.getProperty("taboolib.test.coreJar"));
        byte[] coreKernelBytes = compileJar(
                "taboolib/common/FakeKernel.java",
                "package taboolib.common; public final class FakeKernel { public static String ping(String id) { return \"direct:\" + id; } }"
        );
        byte[] coreEmptyBytes = buildEmptyJar("core.txt", "ok");
        byte[] depEmptyBytes = buildEmptyJar("dep.txt", "ok");

        Map<String, byte[]> repoFiles = new LinkedHashMap<>();
        registerCoreAndDeps(repoFiles, "6.6.0", coreKernelBytes, coreEmptyBytes, depEmptyBytes);
        HttpServer server = startRepoServer(repoFiles, null);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        try {
            File pluginsDir = tempDir.resolve("direct-plugins").toFile();
            pluginsDir.mkdirs();

            String badEnv = "repo-taboolib=http://127.0.0.1:1\ncore-jar=/nonexistent/bad-core.jar\n";
            File pluginJar = buildPluginJar(new File(pluginsDir, "Direct.jar"), "com.direct", "Direct", "6.6", "6.6.0", null, badEnv);

            Map<String, String> overrides = baseOverrides(baseUrl, "direct-libs", "direct-cache");
            overrides.put("core-jar", coreShadowJar.getAbsolutePath());
            prewarmCaches(tempDir.resolve("direct-cache").toFile(), "6.6", "6.6.0", coreKernelBytes, coreEmptyBytes, depEmptyBytes);

            ClassLoader serverParent = ClassLoader.getSystemClassLoader().getParent();
            URL bootUrl = Launcher.class.getProtectionDomain().getCodeSource().getLocation();
            try (MockPluginClassLoader cl = new MockPluginClassLoader(new URL[]{pluginJar.toURI().toURL(), bootUrl}, serverParent)) {
                Object[] res = bootPluginInIsolatedLoader(cl, "com.direct.DirectPlugin", "Direct", pluginJar, overrides, serverParent);
                assertEquals("direct:Direct", res[1]);
                assertTrue(hasSharedLoader("taboolib:loader:6_6"));

                Runnable stop = (Runnable) res[0];
                stop.run();
                stop.run();
            }
            assertFalse(hasSharedLoader("taboolib:loader:6_6"), "Idempotent handle close must release shared loader cleanly");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void testFailurePathsReleaseSharedLoaderLeaseWithoutLeaks() throws Exception {
        ClassLoader serverParent = ClassLoader.getSystemClassLoader().getParent();
        URL bootUrl = Launcher.class.getProtectionDomain().getCodeSource().getLocation();

        File noManifestJar = buildEmptyJarFile(tempDir.resolve("NoManifest.jar").toFile(), "dummy.txt", "x");
        try (MockPluginClassLoader cl = new MockPluginClassLoader(new URL[]{noManifestJar.toURI().toURL(), bootUrl}, serverParent)) {
            Class<?> launcher = cl.loadClass("taboolib.boot.Launcher");
            Throwable ex = assertThrows(Throwable.class, () -> launcher.getMethod(
                    "launch", Class.class, File.class, ClassLoader.class, String.class, Map.class
            ).invoke(null, launcher, noManifestJar, serverParent, "NoManifest", Collections.emptyMap()));
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            assertTrue(cause.getMessage().contains("manifest.properties"), "Unexpected error: " + cause);
        }

        File pluginsDir = tempDir.resolve("fail-plugins").toFile();
        pluginsDir.mkdirs();
        File pluginJar = buildPluginJar(new File(pluginsDir, "Fail.jar"), "com.fail", "Fail", "6.7", "6.7.0", null, null);
        File emptyCoreJar = buildEmptyJarFile(tempDir.resolve("empty-core.jar").toFile(), "empty.txt", "none");
        Map<String, String> overrides = Collections.singletonMap("core-jar", emptyCoreJar.getAbsolutePath());

        try (MockPluginClassLoader cl = new MockPluginClassLoader(new URL[]{pluginJar.toURI().toURL(), bootUrl}, serverParent)) {
            Class<?> pluginCls = cl.loadClass("com.fail.FailPlugin");
            Throwable ex = assertThrows(Throwable.class, () -> pluginCls.getConstructor(
                    File.class, ClassLoader.class, String.class, Map.class
            ).newInstance(pluginJar, serverParent, "Fail", overrides));
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            assertTrue(cause.getMessage().contains("Failed to launch TabooLib runtime"), "Unexpected cause: " + cause);
        }
        assertFalse(hasSharedLoader("taboolib:loader:6_7"), "Failed mount must release ClassLoaderRegistry lease immediately");
    }

    @Test
    void testManifestDeclaredModulesLoadIntoSharedCorePool() throws Exception {
        File coreShadowJar = new File(System.getProperty("taboolib.test.coreJar"));
        byte[] coreWithFakeKernel = augmentJar(
                coreShadowJar,
                "taboolib/common/FakeKernel.java",
                "package taboolib.common; public final class FakeKernel { public static String ping(String id) { return \"std:\" + id; } }"
        );
        byte[] langMarkerJar = compileJar(
                "taboolib/module/lang/StandardBundleProbe.java",
                "package taboolib.module.lang; public final class StandardBundleProbe { public static String tag() { return \"standard-loaded\"; } }"
        );
        byte[] bukkitMarkerJar = compileJar(
                "taboolib/module/ui/BukkitBundleProbe.java",
                "package taboolib.module.ui; public final class BukkitBundleProbe { public static String tag() { return \"bukkit-standard-loaded\"; } }"
        );
        byte[] coreEmptyBytes = buildEmptyJar("core.txt", "ok");
        byte[] depEmptyBytes = buildEmptyJar("dep.txt", "ok");

        String version = "6.8.0";
        Map<String, byte[]> repoFiles = new LinkedHashMap<>();
        registerCoreAndDeps(repoFiles, version, coreWithFakeKernel, coreEmptyBytes, depEmptyBytes);
        repoFiles.put("/io/izzel/taboolib/platform-bukkit/" + version + "/platform-bukkit-" + version + ".jar", coreEmptyBytes);
        repoFiles.put("/io/izzel/taboolib/platform-bukkit/" + version + "/platform-bukkit-" + version + ".jar.sha1",
                Artifact.sha1(coreEmptyBytes).getBytes(StandardCharsets.UTF_8));
        String xseriesPath = "/io/izzel/taboolib/platform-bukkit-xseries/" + version + "/platform-bukkit-xseries-" + version + ".jar";
        byte[] xseriesMarkerJar = compileJar("taboolib/library/xseries/XSeriesProbe.java",
                "package taboolib.library.xseries; public final class XSeriesProbe {}");
        repoFiles.put(xseriesPath, xseriesMarkerJar);
        repoFiles.put(xseriesPath + ".sha1", Artifact.sha1(xseriesMarkerJar).getBytes(StandardCharsets.UTF_8));
        repoFiles.put("/io/izzel/taboolib/minecraft-i18n/" + version + "/minecraft-i18n-" + version + ".jar", langMarkerJar);
        repoFiles.put("/io/izzel/taboolib/minecraft-i18n/" + version + "/minecraft-i18n-" + version + ".jar.sha1",
                Artifact.sha1(langMarkerJar).getBytes(StandardCharsets.UTF_8));
        repoFiles.put("/io/izzel/taboolib/bukkit-ui/" + version + "/bukkit-ui-" + version + ".jar", bukkitMarkerJar);
        repoFiles.put("/io/izzel/taboolib/bukkit-ui/" + version + "/bukkit-ui-" + version + ".jar.sha1",
                Artifact.sha1(bukkitMarkerJar).getBytes(StandardCharsets.UTF_8));

        HttpServer server = startRepoServer(repoFiles, null);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            File pluginsDir = tempDir.resolve("std-plugins").toFile();
            pluginsDir.mkdirs();
            File pluginJar = buildPluginJar(
                    new File(pluginsDir, "StdAuto.jar"), "com.stdauto", "StdAuto", "6.8", version, null, null,
                    "modules=platform-bukkit,minecraft-i18n,bukkit-ui\n"
            );

            ClassLoader serverParent = ClassLoader.getSystemClassLoader().getParent();
            URL bootUrl = Launcher.class.getProtectionDomain().getCodeSource().getLocation();
            Map<String, String> overrides = baseOverrides(baseUrl, "std-libs", "std-cache");
            overrides.put("core-jar", coreShadowJar.getAbsolutePath());

            File cacheDir = tempDir.resolve("std-cache").toFile();
            prewarmCaches(cacheDir, "6.8", version, coreWithFakeKernel, coreEmptyBytes, depEmptyBytes);
            File platCached = ModuleLoader.coreCacheFile(cacheDir, "6.8", version, "platform-bukkit-" + version + ".jar", Artifact.sha1(coreEmptyBytes));
            platCached.getParentFile().mkdirs();
            Files.write(platCached.toPath(), coreEmptyBytes);
            File xseriesCached = ModuleLoader.coreCacheFile(cacheDir, "6.8", version, "platform-bukkit-xseries-" + version + ".jar", Artifact.sha1(xseriesMarkerJar));
            Files.createDirectories(xseriesCached.toPath().getParent());
            Files.write(xseriesCached.toPath(), xseriesMarkerJar);
            File langCached = ModuleLoader.coreCacheFile(cacheDir, "6.8", version, "minecraft-i18n-" + version + ".jar", Artifact.sha1(langMarkerJar));
            langCached.getParentFile().mkdirs();
            Files.write(langCached.toPath(), langMarkerJar);
            File uiCached = ModuleLoader.coreCacheFile(cacheDir, "6.8", version, "bukkit-ui-" + version + ".jar", Artifact.sha1(bukkitMarkerJar));
            uiCached.getParentFile().mkdirs();
            Files.write(uiCached.toPath(), bukkitMarkerJar);

            try (MockPluginClassLoader cl = new MockPluginClassLoader(new URL[]{pluginJar.toURI().toURL(), bootUrl}, serverParent)) {
                Object[] res = bootPluginInIsolatedLoader(cl, "com.stdauto.StdAutoPlugin", "StdAuto", pluginJar, overrides, serverParent);
                assertEquals("std:StdAuto", res[1]);
                assertNotNull(cl.loadClass("taboolib.library.xseries.XSeriesProbe"));

                Class<?> stdProbe = cl.loadClass("taboolib.module.lang.StandardBundleProbe");
                assertEquals("standard-loaded", stdProbe.getMethod("tag").invoke(null));

                Class<?> bukkitProbe = cl.loadClass("taboolib.module.ui.BukkitBundleProbe");
                assertEquals("bukkit-standard-loaded", bukkitProbe.getMethod("tag").invoke(null));

                ((Runnable) res[0]).run();
            }
            assertFalse(hasSharedLoader("taboolib:loader:6_8"));
        } finally {
            server.stop(0);
        }
    }

    private static boolean hasSharedLoader(String key) {
        return ClassLoaderBridge.sharedMap("loaders").containsKey(key);
    }

    private Map<String, String> baseOverrides(String baseUrl, String libsName, String cacheName) {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("repo-central", baseUrl);
        overrides.put("repo-taboolib", baseUrl);
        overrides.put("file-libs", tempDir.resolve(libsName).toFile().getAbsolutePath());
        overrides.put("cache-dir", tempDir.resolve(cacheName).toFile().getAbsolutePath());
        return overrides;
    }

    private static void registerCoreAndDeps(
            Map<String, byte[]> repoFiles, String version, byte[] coreKernelBytes, byte[] coreEmptyBytes, byte[] depEmptyBytes
    ) throws Exception {
        for (String core : ModuleLoader.CORE_MODULES) {
            byte[] body = "common-core".equals(core) ? coreKernelBytes : coreEmptyBytes;
            repoFiles.put("/io/izzel/taboolib/" + core + "/" + version + "/" + core + "-" + version + ".jar", body);
            repoFiles.put("/io/izzel/taboolib/" + core + "/" + version + "/" + core + "-" + version + ".jar.sha1",
                    Artifact.sha1(body).getBytes(StandardCharsets.UTF_8));
        }
        for (String[] dep : ModuleLoader.BOOTSTRAP_DEPS) {
            String path = "/" + dep[0].replace('.', '/') + "/" + dep[1] + "/" + dep[2] + "/" + dep[1] + "-" + dep[2] + ".jar";
            repoFiles.put(path, depEmptyBytes);
            repoFiles.put(path + ".sha1", Artifact.sha1(depEmptyBytes).getBytes(StandardCharsets.UTF_8));
        }
    }

    private static HttpServer startRepoServer(Map<String, byte[]> repoFiles, java.util.function.Consumer<String> onRequest) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String p = ex.getRequestURI().getPath();
            if (onRequest != null) {
                onRequest.accept(p);
            }
            byte[] body = repoFiles.get(p);
            if (body != null) {
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(body); }
            } else {
                ex.sendResponseHeaders(404, -1);
            }
            ex.close();
        });
        server.start();
        return server;
    }

    private static Object[] bootPluginInIsolatedLoader(
            MockPluginClassLoader pluginCl, String pluginClassName, String pluginId,
            File pluginJar, Map<String, String> overrides, ClassLoader serverParent
    ) throws Exception {
        Class<?> pluginCls = pluginCl.loadClass(pluginClassName);
        Object plugin = pluginCls.getConstructor(File.class, ClassLoader.class, String.class, Map.class)
                .newInstance(pluginJar, serverParent, pluginId, overrides);
        String ping = (String) pluginCls.getMethod("ping").invoke(plugin);
        Class<?> kernelCls = (Class<?>) pluginCls.getMethod("kernelClass").invoke(plugin);
        Runnable disable = () -> {
            try {
                pluginCls.getMethod("stop").invoke(plugin);
            } catch (Throwable ex) {
                throw new RuntimeException(ex);
            }
        };
        return new Object[]{disable, ping, kernelCls};
    }

    private void prewarmCaches(File cacheDir, String series, String version, byte[] coreKernelBytes, byte[] coreEmptyBytes, byte[] depBytes) throws Exception {
        String depDigest = Artifact.sha1(depBytes);
        for (String[] dep : ModuleLoader.BOOTSTRAP_DEPS) {
            File cached = ModuleLoader.depCacheFile(cacheDir, dep[1] + "-" + dep[2] + ".jar", depDigest);
            cached.getParentFile().mkdirs();
            Files.write(cached.toPath(), depBytes);
        }
        String kernelDigest = Artifact.sha1(coreKernelBytes);
        String emptyDigest = Artifact.sha1(coreEmptyBytes);
        for (String core : ModuleLoader.CORE_MODULES) {
            boolean isCore = "common-core".equals(core);
            File cached = ModuleLoader.coreCacheFile(cacheDir, series, version, core + "-" + version + ".jar", isCore ? kernelDigest : emptyDigest);
            cached.getParentFile().mkdirs();
            Files.write(cached.toPath(), isCore ? coreKernelBytes : coreEmptyBytes);
        }
    }

    private File buildPluginJar(File out, String pkg, String id, String series, String version, String build, String envContent) throws Exception {
        return buildPluginJar(out, pkg, id, series, version, build, envContent, "bundle=minimal\n");
    }

    private File buildPluginJar(File out, String pkg, String id, String series, String version, String build, String envContent, String extraManifest) throws Exception {
        Path srcDir = tempDir.resolve("src-" + id + "-" + System.nanoTime());
        Path pkgDir = srcDir.resolve(pkg.replace('.', '/'));
        Files.createDirectories(pkgDir);
        String clsName = id + "Plugin";
        Path javaFile = pkgDir.resolve(clsName + ".java");
        String src = "package " + pkg + ";\n"
                + "import java.io.File;\n"
                + "import java.util.Map;\n"
                + "import taboolib.boot.Launcher;\n"
                + "public class " + clsName + " {\n"
                + "    private final Bridge bridge;\n"
                + "    public " + clsName + "(File jar, ClassLoader serverParent, String id, Map<String, String> overrides) {\n"
                + "        Launcher.Handle handle = Launcher.launch(getClass(), jar, serverParent, id, overrides);\n"
                + "        this.bridge = new Bridge(getClass().getClassLoader(), handle);\n"
                + "    }\n"
                + "    public String ping() { return bridge.ping(); }\n"
                + "    public Class<?> kernelClass() { return bridge.kernelClass(); }\n"
                + "    public void stop() { bridge.stop(); }\n"
                + "    static final class Bridge {\n"
                + "        private final ClassLoader cl;\n"
                + "        private final Launcher.Handle handle;\n"
                + "        Bridge(ClassLoader cl, Launcher.Handle handle) { this.cl = cl; this.handle = handle; }\n"
                + "        String ping() {\n"
                + "            try {\n"
                + "                Class<?> k = Class.forName(\"taboolib.common.FakeKernel\", true, cl);\n"
                + "                return (String) k.getMethod(\"ping\", String.class).invoke(null, handle.pluginId);\n"
                + "            } catch (Throwable ex) { throw new RuntimeException(ex); }\n"
                + "        }\n"
                + "        Class<?> kernelClass() {\n"
                + "            try { return Class.forName(\"taboolib.common.FakeKernel\", true, cl); }\n"
                + "            catch (Throwable ex) { throw new RuntimeException(ex); }\n"
                + "        }\n"
                + "        void stop() { handle.close(); }\n"
                + "    }\n"
                + "}\n";
        Files.write(javaFile, src.getBytes(StandardCharsets.UTF_8));

        Path classesDir = tempDir.resolve("cls-" + id + "-" + System.nanoTime());
        Files.createDirectories(classesDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        String cp = new File(Launcher.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getAbsolutePath();
        int rc = compiler.run(null, null, null, "-cp", cp, "-d", classesDir.toString(), javaFile.toString());
        assertEquals(0, rc, "Plugin stub compilation must succeed");

        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(out))) {
            jos.putNextEntry(new JarEntry("META-INF/taboolib/manifest.properties"));
            StringBuilder manifest = new StringBuilder();
            manifest.append("runtime-mode=shared\n");
            if (series != null) {
                manifest.append("series=").append(series).append('\n');
            }
            manifest.append("version=").append(version).append('\n');
            if (build != null) {
                manifest.append("build=").append(build).append('\n');
            }
            manifest.append(extraManifest != null ? extraManifest : "")
                    .append("kotlin=null\nkotlin-coroutines=null\n")
                    .append("plugin-id=").append(id).append('\n')
                    .append("plugin-package=").append(pkg).append('\n');
            jos.write(manifest.toString().getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();

            if (envContent != null) {
                jos.putNextEntry(new JarEntry("META-INF/taboolib/env.properties"));
                jos.write(envContent.getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();
            }

            for (String suffix : new String[]{"", "$Bridge"}) {
                String rel = pkg.replace('.', '/') + "/" + clsName + suffix + ".class";
                jos.putNextEntry(new JarEntry(rel));
                jos.write(Files.readAllBytes(classesDir.resolve(rel)));
                jos.closeEntry();
            }
        }
        return out;
    }

    private static void buildManifestOnlyJar(File out, String manifest) throws Exception {
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(out))) {
            jos.putNextEntry(new JarEntry("META-INF/taboolib/manifest.properties"));
            jos.write(manifest.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
    }

    private byte[] augmentJar(File baseJar, String relJava, String source) throws Exception {
        byte[] extraJar = compileJar(relJava, source);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        java.util.Set<String> seen = new java.util.HashSet<>();
        byte[] buf = new byte[8192];
        try (JarOutputStream jos = new JarOutputStream(baos)) {
            try (JarFile jf = new JarFile(baseJar)) {
                Enumeration<JarEntry> entries = jf.entries();
                while (entries.hasMoreElements()) {
                    JarEntry e = entries.nextElement();
                    if (e.isDirectory() || !seen.add(e.getName())) {
                        continue;
                    }
                    jos.putNextEntry(new JarEntry(e.getName()));
                    try (java.io.InputStream in = jf.getInputStream(e)) {
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            jos.write(buf, 0, n);
                        }
                    }
                    jos.closeEntry();
                }
            }
            try (java.util.jar.JarInputStream jis = new java.util.jar.JarInputStream(new java.io.ByteArrayInputStream(extraJar))) {
                JarEntry e;
                while ((e = jis.getNextJarEntry()) != null) {
                    if (e.isDirectory() || !seen.add(e.getName())) {
                        continue;
                    }
                    jos.putNextEntry(new JarEntry(e.getName()));
                    int n;
                    while ((n = jis.read(buf)) != -1) {
                        jos.write(buf, 0, n);
                    }
                    jos.closeEntry();
                }
            }
        }
        return baos.toByteArray();
    }

    private byte[] compileJar(String relJava, String source) throws Exception {
        Path work = tempDir.resolve("k-" + System.nanoTime());
        Path javaFile = work.resolve("src/" + relJava);
        Path outDir = work.resolve("out");
        Files.createDirectories(javaFile.getParent());
        Files.createDirectories(outDir);
        Files.write(javaFile, source.getBytes(StandardCharsets.UTF_8));
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, compiler.run(null, null, null, "-d", outDir.toString(), javaFile.toString()));

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (JarOutputStream jos = new JarOutputStream(baos)) {
            String relCls = relJava.replace(".java", ".class");
            jos.putNextEntry(new JarEntry(relCls));
            jos.write(Files.readAllBytes(outDir.resolve(relCls)));
            jos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static byte[] buildEmptyJar(String entryName, String text) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (JarOutputStream jos = new JarOutputStream(baos)) {
            jos.putNextEntry(new JarEntry(entryName));
            jos.write(text.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static File buildEmptyJarFile(File out, String entryName, String text) throws Exception {
        Files.write(out.toPath(), buildEmptyJar(entryName, text));
        return out;
    }

    private static final class MockPluginClassLoader extends URLClassLoader {
        @SuppressWarnings("unused")
        private ClassLoader libraryLoader;

        MockPluginClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c != null) {
                    return c;
                }
                if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("sun.") || name.startsWith("jdk.")) {
                    return super.loadClass(name, resolve);
                }
                try {
                    c = findClass(name);
                    if (resolve) {
                        resolveClass(c);
                    }
                    return c;
                } catch (ClassNotFoundException ignored) {
                }
                ClassLoader lib = this.libraryLoader;
                if (lib != null) {
                    try {
                        c = lib.loadClass(name);
                        if (resolve) {
                            resolveClass(c);
                        }
                        return c;
                    } catch (ClassNotFoundException ignored) {
                    }
                }
                return super.loadClass(name, resolve);
            }
        }
    }
}

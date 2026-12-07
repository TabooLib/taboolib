package taboolib.loader;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import taboolib.boot.MavenRepository.Artifact;
import taboolib.boot.PluginManifest;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * L3：核心底座并发竞争、故障注入、损坏缓存自愈、动态扩池与 30 轮热重载零泄漏压测。
 */
public class RuntimeFaultAndConcurrencyTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        RuntimeLoader.resetForTesting();
    }

    static final class MockPluginCL extends URLClassLoader {
        @SuppressWarnings("unused")
        private ClassLoader libraryLoader;

        MockPluginCL(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        ClassLoader getLibraryLoaderField() {
            return libraryLoader;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c != null) return c;
                if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("sun.") || name.startsWith("jdk.")) {
                    return super.loadClass(name, resolve);
                }
                try {
                    c = findClass(name);
                    if (resolve) resolveClass(c);
                    return c;
                } catch (ClassNotFoundException ignored) {
                }
                ClassLoader lib = this.libraryLoader;
                if (lib != null) {
                    try {
                        c = lib.loadClass(name);
                        if (resolve) resolveClass(c);
                        return c;
                    } catch (ClassNotFoundException ignored) {
                    }
                }
                return super.loadClass(name, resolve);
            }
        }
    }

    @Test
    void testConcurrentLaunchStormSharesSinglePoolsAndReleasesCleanly() throws Exception {
        int threads = 8;
        File pluginsDir = tempDir.resolve("plugins").toFile();
        File rawDir = tempDir.resolve("raw").toFile();
        File cacheDir = tempDir.resolve("cache").toFile();
        File libsDir = tempDir.resolve("libs").toFile();
        pluginsDir.mkdirs();
        rawDir.mkdirs();

        File rawDep = buildSimpleClassJar(new File(rawDir, "kotlin-fake.jar"), "kotlin/StormDep", "ok");
        File rawCore = buildSimpleClassJar(new File(rawDir, "core-fake.jar"), "taboolib/StormCore", "ok");
        Map<String, File> depRaw = Collections.singletonMap("kotlin-fake", rawDep);
        Map<String, File> coreRaw = Collections.singletonMap("core-fake", rawCore);
        ModuleLoader.Config cfg = new ModuleLoader.Config(
                "http://127.0.0.1:1", "http://127.0.0.1:1",
                libsDir, cacheDir, false, false
        );

        List<File> pluginJars = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            pluginJars.add(writeManifestJar(
                    new File(pluginsDir, "Storm" + i + ".jar"),
                    "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nbundle=minimal\nplugin-id=Storm" + i + "\n"
            ));
        }
        PluginManifest.MergedManifest merged = PluginManifest.getOrScan(pluginsDir, "6.5");
        ClassLoader serverParent = ClassLoader.getSystemClassLoader().getParent();

        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        List<RuntimeLayers.Lease> leases = Collections.synchronizedList(new ArrayList<>());
        List<MockPluginCL> loaders = Collections.synchronizedList(new ArrayList<>());
        try {
            List<Future<Class<?>[]>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final File pJar = pluginJars.get(i);
                futures.add(exec.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    MockPluginCL cl = new MockPluginCL(new URL[]{pJar.toURI().toURL()}, serverParent);
                    loaders.add(cl);
                    RuntimeLayers.Session s = RuntimeLayers.openSession(PluginManifest.readManifest(pJar), merged, serverParent);
                    try {
                        ModuleLoader.Prepared prep = ModuleLoader.prepareFromRawJars(s, depRaw, coreRaw, false, cfg);
                        RuntimeLayers.Lease lease = s.commit(prep, cl);
                        leases.add(lease);
                        return new Class<?>[]{
                                cl.loadClass("taboolib.deps.kotlin.StormDep"),
                                cl.loadClass("taboolib.StormCore")
                        };
                    } catch (Throwable ex) {
                        s.abort();
                        throw ex;
                    }
                }));
            }
            Class<?>[] first = futures.get(0).get(30, TimeUnit.SECONDS);
            for (Future<Class<?>[]> f : futures) {
                Class<?>[] pair = f.get(30, TimeUnit.SECONDS);
                assertSame(first[0], pair[0], "All concurrent plugins must share exact same DepsLayer class");
                assertSame(first[1], pair[1], "All concurrent plugins must share exact same CoreLayer class");
            }
            assertEquals(threads, leases.get(0).core.activePluginCount());

            // 并发关闭所有租约
            CyclicBarrier closeBarrier = new CyclicBarrier(threads);
            List<Future<?>> closeFutures = new ArrayList<>();
            for (RuntimeLayers.Lease lease : leases) {
                closeFutures.add(exec.submit(() -> {
                    closeBarrier.await(10, TimeUnit.SECONDS);
                    lease.close();
                    return null;
                }));
            }
            for (Future<?> f : closeFutures) f.get(15, TimeUnit.SECONDS);
            assertEquals(0, leases.get(0).core.activePluginCount());
        } finally {
            exec.shutdownNow();
            for (MockPluginCL cl : loaders) {
                try { cl.close(); } catch (IOException ignored) {}
            }
        }
    }

    @Test
    void testCorruptedAndTruncatedCacheJarsSelfHealAutomatically() throws Exception {
        File rawDir = tempDir.resolve("raw").toFile();
        File cacheDir = tempDir.resolve("cache").toFile();
        File libsDir = tempDir.resolve("libs").toFile();
        File pluginsDir = tempDir.resolve("plugins").toFile();
        rawDir.mkdirs();
        pluginsDir.mkdirs();

        File rawDep = buildSimpleClassJar(new File(rawDir, "dep-heal.jar"), "kotlin/HealDep", "healed-dep");
        File rawCore = buildSimpleClassJar(new File(rawDir, "core-heal.jar"), "taboolib/HealCore", "healed-core");
        File pluginJar = writeManifestJar(
                new File(pluginsDir, "Healer.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nbundle=minimal\nplugin-id=Healer\n"
        );
        ModuleLoader.Config cfg = new ModuleLoader.Config(
                "http://127.0.0.1:1", "http://127.0.0.1:1",
                libsDir, cacheDir, false, false
        );
        Map<String, File> depRaw = Collections.singletonMap("dep-heal", rawDep);
        Map<String, File> coreRaw = Collections.singletonMap("core-heal", rawCore);
        ClassLoader serverParent = ClassLoader.getSystemClassLoader().getParent();

        // 首次正常落盘缓存以获得真实缓存路径
        File cachedDep;
        File cachedCore;
        try (MockPluginCL cl1 = new MockPluginCL(new URL[]{pluginJar.toURI().toURL()}, serverParent)) {
            RuntimeLayers.Session s1 = RuntimeLayers.openSession(PluginManifest.readManifest(pluginJar), PluginManifest.MergedManifest.EMPTY, serverParent);
            ModuleLoader.Prepared p1 = ModuleLoader.prepareFromRawJars(s1, depRaw, coreRaw, false, cfg);
            cachedDep = p1.depJars.get("dep-heal");
            cachedCore = p1.coreJars.get("core-heal");
            assertTrue(cachedDep.isFile());
            assertTrue(cachedCore.isFile());
            try (RuntimeLayers.Lease ignored = s1.commit(p1, cl1)) {
                assertEquals(1, p1.depRelocatedCount);
                assertEquals(1, p1.coreRelocatedCount);
            }
        }
        RuntimeLoader.resetForTesting();

        // 故障注入：用 3 种破坏形态覆写缓存文件（0 字节、非 ZIP 垃圾字节、截断 ZIP 头）
        byte[][] corruptions = new byte[][]{
                new byte[0],
                "NOT_A_VALID_JAR_FILE_CORRUPTED_BYTES".getBytes(StandardCharsets.UTF_8),
                new byte[]{0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00} // 截断的 PK 头
        };
        for (byte[] badBytes : corruptions) {
            Files.write(cachedDep.toPath(), badBytes);
            Files.write(cachedCore.toPath(), badBytes);
            try (MockPluginCL cl = new MockPluginCL(new URL[]{pluginJar.toURI().toURL()}, serverParent)) {
                RuntimeLayers.Session s = RuntimeLayers.openSession(PluginManifest.readManifest(pluginJar), PluginManifest.MergedManifest.EMPTY, serverParent);
                ModuleLoader.Prepared p = ModuleLoader.prepareFromRawJars(s, depRaw, coreRaw, false, cfg);
                assertEquals(1, p.depRelocatedCount, "Corrupted dep cache must trigger self-healing re-relocation");
                assertEquals(1, p.coreRelocatedCount, "Corrupted core cache must trigger self-healing re-relocation");
                try (RuntimeLayers.Lease ignored = s.commit(p, cl)) {
                    assertEquals("healed-dep", cl.loadClass("taboolib.deps.kotlin.HealDep").getMethod("ping").invoke(null));
                    assertEquals("healed-core", cl.loadClass("taboolib.HealCore").getMethod("ping").invoke(null));
                }
            }
            RuntimeLoader.resetForTesting();
        }
    }

    @Test
    void testSha1TamperRejectionAndHttp500RollbackPreservesHealthyPeer() throws Exception {
        byte[] realJar = buildSimpleClassJarBytes("taboolib/TamperTarget", "ok");
        String wrongSha1 = "0000000000000000000000000000000000000000";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/org/tamper/bad/1.0/bad-1.0.jar", ex -> {
            ex.sendResponseHeaders(200, realJar.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(realJar); }
        });
        server.createContext("/org/tamper/bad/1.0/bad-1.0.jar.sha1", ex -> {
            byte[] b = wrongSha1.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        server.createContext("/io/izzel/taboolib/", ex -> {
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        File libsDir = tempDir.resolve("libs").toFile();
        File cacheDir = tempDir.resolve("cache").toFile();
        File pluginsDir = tempDir.resolve("plugins").toFile();
        File rawDir = tempDir.resolve("raw").toFile();
        pluginsDir.mkdirs();
        rawDir.mkdirs();
        ModuleLoader.Config cfg = new ModuleLoader.Config(baseUrl, baseUrl, libsDir, cacheDir, false, false);

        try {
            // 1. SHA-1 篡改必须被拒绝且不落盘污染 libraries/
            assertThrows(IOException.class, () -> ModuleLoader.resolveArtifact(baseUrl, "org.tamper", "bad", "1.0", cfg));
            File targetLocal = new File(libsDir, "org/tamper/bad/1.0/bad-1.0.jar");
            assertFalse(targetLocal.exists(), "Tampered artifact must never remain in libraries/");

            // 2. 插件 A 正常存活时，插件 B 启动期间遇到 HTTP 500 必须原子回滚，不泄漏引用计数、不污染 B 的 CL、不影响 A
            File rawDep = buildSimpleClassJar(new File(rawDir, "peer-dep.jar"), "kotlin/PeerDep", "peer-dep");
            File rawCore = buildSimpleClassJar(new File(rawDir, "peer-core.jar"), "taboolib/PeerCore", "peer-core");
            File jarA = writeManifestJar(new File(pluginsDir, "PeerA.jar"),
                    "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nbundle=minimal\nplugin-id=PeerA\n");
            File jarB = writeManifestJar(new File(pluginsDir, "PeerB.jar"),
                    "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nbundle=minimal\nmodules=nonexistent-http500-mod\nplugin-id=PeerB\n");

            ClassLoader serverParent = ClassLoader.getSystemClassLoader().getParent();
            try (MockPluginCL clA = new MockPluginCL(new URL[]{jarA.toURI().toURL()}, serverParent);
                 MockPluginCL clB = new MockPluginCL(new URL[]{jarB.toURI().toURL()}, serverParent)) {
                RuntimeLayers.Session sA = RuntimeLayers.openSession(PluginManifest.readManifest(jarA), PluginManifest.MergedManifest.EMPTY, serverParent);
                ModuleLoader.Prepared pA = ModuleLoader.prepareFromRawJars(
                        sA,
                        Collections.singletonMap("peer-dep", rawDep),
                        Collections.singletonMap("peer-core", rawCore),
                        false, cfg
                );
                try (RuntimeLayers.Lease leaseA = sA.commit(pA, clA)) {
                    assertEquals(1, leaseA.core.activePluginCount());

                    // 尝试用 RuntimeLoader.load 加载 B（下载触发 HTTP 500）
                    Properties env = new Properties();
                    env.setProperty("repo-central", baseUrl);
                    env.setProperty("repo-taboolib", baseUrl);
                    env.setProperty("file-libs", libsDir.getAbsolutePath());
                    env.setProperty("cache-dir", cacheDir.getAbsolutePath());
                    assertThrows(Exception.class, () -> RuntimeLoader.load(jarB, pluginsDir, clB, serverParent, "PeerB", "com.peer.b.Entry", env));

                    // 断言回滚彻底：activePluginCount 仍为 1，B 的 libraryLoader 仍为 null，A 仍健康运行
                    assertEquals(1, leaseA.core.activePluginCount(), "Failed plugin B must roll back CorePool lease");
                    assertNull(clB.getLibraryLoaderField(), "Failed plugin B must not have router installed");
                    assertEquals("peer-core", clA.loadClass("taboolib.PeerCore").getMethod("ping").invoke(null));
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void testSplitRuntimeGuardUnderConcurrencyAndDynamicCorePoolExpansion() throws Exception {
        File pluginsDir = tempDir.resolve("plugins").toFile();
        File rawDir = tempDir.resolve("raw").toFile();
        File cacheDir = tempDir.resolve("cache").toFile();
        File libsDir = tempDir.resolve("libs").toFile();
        pluginsDir.mkdirs();
        rawDir.mkdirs();

        File rawDep = buildSimpleClassJar(new File(rawDir, "dyn-dep.jar"), "kotlin/DynDep", "dyn-dep");
        File rawModA = buildSimpleClassJar(new File(rawDir, "mod-a.jar"), "taboolib/ModA", "from-mod-a");
        File rawModB = buildSimpleClassJar(new File(rawDir, "mod-b.jar"), "taboolib/ModB", "from-mod-b");
        ModuleLoader.Config cfg = new ModuleLoader.Config(
                "http://127.0.0.1:1", "http://127.0.0.1:1",
                libsDir, cacheDir, false, false
        );

        File jarAnchor = writeManifestJar(new File(pluginsDir, "Anchor.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nbundle=minimal\nplugin-id=Anchor\n");
        File jarHigher = writeManifestJar(new File(tempDir.toFile(), "Higher.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.9\nbundle=minimal\nplugin-id=Higher\n");
        File jarExpander = writeManifestJar(new File(pluginsDir, "Expander.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nbundle=minimal\nplugin-id=Expander\n");

        ClassLoader serverParent = ClassLoader.getSystemClassLoader().getParent();
        try (MockPluginCL clAnchor = new MockPluginCL(new URL[]{jarAnchor.toURI().toURL()}, serverParent);
             MockPluginCL clExpander = new MockPluginCL(new URL[]{jarExpander.toURI().toURL()}, serverParent)) {
            RuntimeLayers.Session sAnchor = RuntimeLayers.openSession(PluginManifest.readManifest(jarAnchor), PluginManifest.MergedManifest.EMPTY, serverParent);
            ModuleLoader.Prepared pAnchor = ModuleLoader.prepareFromRawJars(
                    sAnchor, Collections.singletonMap("dyn-dep", rawDep), Collections.singletonMap("mod-a", rawModA), false, cfg
            );
            try (RuntimeLayers.Lease leaseAnchor = sAnchor.commit(pAnchor, clAnchor)) {
                int initialCoreUrls = leaseAnchor.core.classLoader().getURLs().length;

                // 并发防分裂竞争：3 个高版本 6.5.9 与 3 个合法 6.5.0 同时接入
                CyclicBarrier barrier = new CyclicBarrier(6);
                ExecutorService exec = Executors.newFixedThreadPool(6);
                AtomicInteger refused = new AtomicInteger();
                List<RuntimeLayers.Lease> okLeases = Collections.synchronizedList(new ArrayList<>());
                List<MockPluginCL> okLoaders = Collections.synchronizedList(new ArrayList<>());
                try {
                    List<Future<?>> fs = new ArrayList<>();
                    for (int i = 0; i < 6; i++) {
                        final boolean tooHigh = (i % 2 == 0);
                        final int idx = i;
                        fs.add(exec.submit(() -> {
                            barrier.await(10, TimeUnit.SECONDS);
                            if (tooHigh) {
                                IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                                        RuntimeLayers.openSession(PluginManifest.readManifest(jarHigher), PluginManifest.MergedManifest.EMPTY, serverParent));
                                assertTrue(ex.getMessage().contains("REFUSE_SPLIT_RUNTIME"));
                                refused.incrementAndGet();
                            } else {
                                MockPluginCL cl = new MockPluginCL(new URL[]{jarAnchor.toURI().toURL()}, serverParent);
                                okLoaders.add(cl);
                                PluginManifest m = PluginManifest.readManifest(writeManifestJar(
                                        new File(tempDir.toFile(), "Valid" + idx + ".jar"),
                                        "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nbundle=minimal\nplugin-id=Valid" + idx + "\n"
                                ));
                                RuntimeLayers.Session s = RuntimeLayers.openSession(m, PluginManifest.MergedManifest.EMPTY, serverParent);
                                ModuleLoader.Prepared p = ModuleLoader.prepareFromRawJars(
                                        s, Collections.singletonMap("dyn-dep", rawDep), Collections.singletonMap("mod-a", rawModA), false, cfg
                                );
                                okLeases.add(s.commit(p, cl));
                            }
                            return null;
                        }));
                    }
                    for (Future<?> f : fs) f.get(20, TimeUnit.SECONDS);
                    assertEquals(3, refused.get());
                    assertEquals(4, leaseAnchor.core.activePluginCount());
                } finally {
                    for (RuntimeLayers.Lease l : okLeases) l.close();
                    for (MockPluginCL cl : okLoaders) cl.close();
                    exec.shutdownNow();
                }
                assertEquals(1, leaseAnchor.core.activePluginCount());

                // 动态扩池：Expander 接入并把 mod-b 追加挂入同一个存活 CorePool
                RuntimeLayers.Session sExp = RuntimeLayers.openSession(PluginManifest.readManifest(jarExpander), PluginManifest.MergedManifest.EMPTY, serverParent);
                Map<String, File> expandedCore = new LinkedHashMap<>();
                expandedCore.put("mod-a", rawModA);
                expandedCore.put("mod-b", rawModB);
                ModuleLoader.Prepared pExp = ModuleLoader.prepareFromRawJars(
                        sExp, Collections.singletonMap("dyn-dep", rawDep), expandedCore, false, cfg
                );
                assertEquals(1, pExp.coreRelocatedCount, "Only newly added mod-b should be relocated");
                try (RuntimeLayers.Lease leaseExp = sExp.commit(pExp, clExpander)) {
                    assertSame(leaseAnchor.core.classLoader(), leaseExp.core.classLoader());
                    assertEquals(initialCoreUrls + 1, leaseExp.core.classLoader().getURLs().length);
                    Class<?> modBFromExp = clExpander.loadClass("taboolib.ModB");
                    Class<?> modBFromAnchor = clAnchor.loadClass("taboolib.ModB");
                    assertSame(modBFromExp, modBFromAnchor);
                    assertEquals("from-mod-b", modBFromExp.getMethod("ping").invoke(null));
                }
            }
        }
    }

    @Test
    void testThirtyRoundHotReloadWithAnchorPluginHasZeroClassLoaderLeak() throws Exception {
        File pluginsDir = tempDir.resolve("plugins").toFile();
        File rawDir = tempDir.resolve("raw").toFile();
        File cacheDir = tempDir.resolve("cache").toFile();
        File libsDir = tempDir.resolve("libs").toFile();
        pluginsDir.mkdirs();
        rawDir.mkdirs();

        File rawDep = buildSimpleClassJar(new File(rawDir, "gc-dep.jar"), "kotlin/GcDep", "dep-ok");
        File rawCore = buildSimpleClassJar(new File(rawDir, "gc-core.jar"), "taboolib/GcCore", "core-ok");
        ModuleLoader.Config cfg = new ModuleLoader.Config(
                "http://127.0.0.1:1", "http://127.0.0.1:1",
                libsDir, cacheDir, false, false
        );
        Map<String, File> depRaw = Collections.singletonMap("gc-dep", rawDep);
        Map<String, File> coreRaw = Collections.singletonMap("gc-core", rawCore);
        ClassLoader serverParent = ClassLoader.getSystemClassLoader().getParent();

        File anchorJar = writeManifestJar(new File(pluginsDir, "Anchor.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nbundle=minimal\nplugin-id=Anchor\n");
        File hotJar = buildHotPluginJar(new File(pluginsDir, "HotPlugin.jar"),
                "com/hot/Worker",
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nbundle=minimal\nplugin-id=HotPlugin\n");

        try (MockPluginCL clAnchor = new MockPluginCL(new URL[]{anchorJar.toURI().toURL()}, serverParent)) {
            RuntimeLayers.Session sAnchor = RuntimeLayers.openSession(PluginManifest.readManifest(anchorJar), PluginManifest.MergedManifest.EMPTY, serverParent);
            ModuleLoader.Prepared pAnchor = ModuleLoader.prepareFromRawJars(sAnchor, depRaw, coreRaw, false, cfg);
            try (RuntimeLayers.Lease leaseAnchor = sAnchor.commit(pAnchor, clAnchor)) {
                List<WeakReference<ClassLoader>> refs = new ArrayList<>();
                for (int round = 0; round < 30; round++) {
                    refs.add(runOneHotReloadRound(hotJar, serverParent, depRaw, coreRaw, cfg));
                    assertEquals(1, leaseAnchor.core.activePluginCount(), "Round " + round + " must release lease cleanly");
                }
                for (int gc = 0; gc < 15; gc++) {
                    System.gc();
                    Thread.sleep(20);
                    if (countAlive(refs) == 0) break;
                }
                assertEquals(0, countAlive(refs), "All 30 hot-reloaded PluginClassLoaders must be GC-collected");
                assertEquals("core-ok", clAnchor.loadClass("taboolib.GcCore").getMethod("ping").invoke(null));
            }
        }
    }

    private static WeakReference<ClassLoader> runOneHotReloadRound(
            File hotJar, ClassLoader serverParent, Map<String, File> depRaw, Map<String, File> coreRaw, ModuleLoader.Config cfg
    ) throws Exception {
        MockPluginCL cl = new MockPluginCL(new URL[]{hotJar.toURI().toURL()}, serverParent);
        RuntimeLayers.Session session = RuntimeLayers.openSession(PluginManifest.readManifest(hotJar), PluginManifest.MergedManifest.EMPTY, serverParent);
        ModuleLoader.Prepared prep = ModuleLoader.prepareFromRawJars(session, depRaw, coreRaw, false, cfg);
        try (RuntimeLayers.Lease ignored = session.commit(prep, cl)) {
            Class<?> worker = cl.loadClass("com.hot.Worker");
            String res = CompletableFuture.supplyAsync(() -> {
                try {
                    return (String) worker.getMethod("ping").invoke(null);
                } catch (Throwable ex) {
                    throw new RuntimeException(ex);
                }
            }).get(10, TimeUnit.SECONDS);
            assertEquals("hot-ok", res);
            assertEquals("core-ok", cl.loadClass("taboolib.GcCore").getMethod("ping").invoke(null));
        } finally {
            cl.close();
        }
        return new WeakReference<>(cl);
    }

    private static int countAlive(List<WeakReference<ClassLoader>> refs) {
        int alive = 0;
        for (WeakReference<ClassLoader> ref : refs) {
            if (ref.get() != null) alive++;
        }
        return alive;
    }

    private static File writeManifestJar(File jar, String manifestText) throws IOException {
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(jar))) {
            jos.putNextEntry(new JarEntry(ModuleLoader.META_INF_DIR + "manifest.properties"));
            jos.write(manifestText.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return jar;
    }

    private static File buildHotPluginJar(File jar, String classInternal, String manifestText) throws IOException {
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(jar))) {
            jos.putNextEntry(new JarEntry(ModuleLoader.META_INF_DIR + "manifest.properties"));
            jos.write(manifestText.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry(classInternal + ".class"));
            jos.write(generatePingClass(classInternal, "hot-ok"));
            jos.closeEntry();
        }
        return jar;
    }

    private static File buildSimpleClassJar(File jar, String classInternal, String returnVal) throws IOException {
        Files.write(jar.toPath(), buildSimpleClassJarBytes(classInternal, returnVal));
        return jar;
    }

    private static byte[] buildSimpleClassJarBytes(String classInternal, String returnVal) throws IOException {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        try (JarOutputStream jos = new JarOutputStream(baos)) {
            jos.putNextEntry(new JarEntry(classInternal + ".class"));
            jos.write(generatePingClass(classInternal, returnVal));
            jos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static byte[] generatePingClass(String internalName, String returnVal) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "ping", "()Ljava/lang/String;", null, null);
        mv.visitCode();
        mv.visitLdcInsn(returnVal);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(1, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}

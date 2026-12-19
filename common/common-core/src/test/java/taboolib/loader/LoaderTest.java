package taboolib.loader;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import taboolib.boot.ClassLoaderRegistry;
import taboolib.boot.MavenRepository.Artifact;
import taboolib.boot.PluginManifest;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code taboolib.loader} 单元测试：
 * 覆盖 {@link ModuleLoader}（内置底座依赖、固定改包表与并发拉取/共享核缓存）、
 * {@link PluginManifest} Pre-scan 与防分裂门禁、{@link RuntimeLayers} 一次性挂载。
 */
public class LoaderTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        RuntimeLoader.resetForTesting();
    }

    @Test
    void testLoaderIdOfSelectsLoaderOfOwnCoreAmongMultipleSeries() throws Exception {
        ClassLoader server = LoaderTest.class.getClassLoader();
        ClassLoaderRegistry.Lease pool63 = ClassLoaderRegistry.acquire(RuntimeLayers.loaderId("6.3"), server, "plugin-63");
        ClassLoaderRegistry.Lease pool65 = ClassLoaderRegistry.acquire(RuntimeLayers.loaderId("6.5"), server, "plugin-65");
        RuntimeLayers.DepsLayer deps = RuntimeLayers.acquireDeps(server, "plugin-65");
        RuntimeLayers.CoreLayer core = RuntimeLayers.acquireCore("6.5", "6.5.0", 1, deps, "plugin-65");

        assertEquals(RuntimeLayers.loaderId("6.5"), RuntimeLayers.loaderIdOf(core.classLoader()));
        assertNull(RuntimeLayers.loaderIdOf(deps.classLoader()));
        assertNull(RuntimeLayers.loaderIdOf(server));
        try (ClassLoaderRegistry.Lease picked = ClassLoaderRegistry.acquireExisting(RuntimeLayers.loaderIdOf(core.classLoader()), "probe")) {
            assertNotNull(picked);
            assertSame(pool65.loader(), picked.loader());
            assertNotSame(pool63.loader(), picked.loader());
        }

        // resetForTesting 强制关闭后，残留租约挂载会明确失败
        RuntimeLoader.resetForTesting();
        assertThrows(IllegalStateException.class, () -> pool65.addJar(new File(tempDir.toFile(), "late.jar")));
        assertNull(RuntimeLayers.loaderIdOf(core.classLoader()));
    }

    @Test
    void testModuleLoaderBootstrapDepsAndFixedRelocationMap() {
        assertTrue(ModuleLoader.CORE_MODULES.contains("common-core"));
        assertTrue(ModuleLoader.CORE_MODULES.contains("common-util"));
        assertTrue(ModuleLoader.CORE_MODULES.contains("common-platform-api"));
        assertTrue(java.util.Arrays.stream(ModuleLoader.BOOTSTRAP_DEPS).anyMatch(a -> "reflex".equals(a[1])));
        assertTrue(java.util.Arrays.stream(ModuleLoader.BOOTSTRAP_DEPS).anyMatch(a -> "analyser".equals(a[1])));
        assertTrue(java.util.Arrays.stream(ModuleLoader.BOOTSTRAP_DEPS).anyMatch(a -> "asm".equals(a[1])));
        assertTrue(java.util.Arrays.stream(ModuleLoader.BOOTSTRAP_DEPS).anyMatch(a -> "asm-commons".equals(a[1])));
        // asm-commons 依赖 tree API，incision 织入直接使用 ClassNode；缺少 asm-tree 会在运行期 NoClassDefFoundError。
        for (String artifact : new String[]{"asm-tree", "asm-analysis", "asm-util"}) {
            assertTrue(java.util.Arrays.stream(ModuleLoader.BOOTSTRAP_DEPS).anyMatch(a -> artifact.equals(a[1])), artifact);
        }

        assertEquals("taboolib/deps/kotlin/", ModuleLoader.DEPS_RELOCATION_MAP.get("kotlin/"));
        assertEquals("taboolib/deps/kotlinx/coroutines/", ModuleLoader.DEPS_RELOCATION_MAP.get("kotlinx/coroutines/"));
        assertEquals("taboolib/deps/org/tabooproject/reflex/", ModuleLoader.DEPS_RELOCATION_MAP.get("taboolib/library/reflex/"));
        assertEquals("taboolib/deps/org/objectweb/asm/", ModuleLoader.DEPS_RELOCATION_MAP.get("org/objectweb/asm9/"));
    }

    @Test
    void testPreScanSelectsHighestVersionsAndEnforcesSplitGuard() throws Exception {
        File pluginsDir = tempDir.resolve("plugins").toFile();
        pluginsDir.mkdirs();

        assertTrue(PluginManifest.compareVersion("6.5.2+b12", 0, "6.5.2+5", 0) > 0);
        assertTrue(PluginManifest.compareVersion("6.5.2", 0, "6.5.2-RC1", 0) > 0);

        writeManifestJar(new File(pluginsDir, "broken.jar"), "runtime-mode=shared\nversion=\nseries=\n");
        writeManifestJar(new File(pluginsDir, "alpha.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.2\nbuild=10\nkotlin=1.8.22\nplugin-id=Alpha\n");
        writeManifestJar(new File(pluginsDir, "beta.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.1\nkotlin=2.0.21\nmodules=bukkit-nms\nplugin-id=Beta\n");

        PluginManifest.MergedManifest merged = PluginManifest.getOrScan(pluginsDir, "6.5");
        assertFalse(merged.isEmpty());
        assertEquals("6.5.2", merged.version);
        assertEquals(10, merged.build);
        assertEquals("2.0.21", merged.kotlinVersion);
        assertTrue(merged.modules.contains("bukkit-nms"));

        PluginManifest mAlpha = PluginManifest.readManifest(new File(pluginsDir, "alpha.jar"));
        MockPluginClassLoader clA = new MockPluginClassLoader(getClass().getClassLoader());
        RuntimeLayers.Session sA = RuntimeLayers.openSession(mAlpha, merged, getClass().getClassLoader());
        // openSession 阶段尚未修改宿主 ClassLoader
        assertNull(clA.libraryLoader);
        ModuleLoader.Prepared emptyPrep = new ModuleLoader.Prepared(
                Collections.emptyMap(), Collections.emptyMap(), false, 0, 0
        );
        RuntimeLayers.Lease leaseA = sA.commit(emptyPrep, clA);
        assertSame(leaseA.router.router, clA.libraryLoader);
        assertEquals(1, leaseA.core.activePluginCount());

        // 热加载更高版本插件必须被拒绝脑裂
        File hotJar = new File(tempDir.toFile(), "hot.jar");
        writeManifestJar(hotJar, "runtime-mode=shared\nseries=6.5\nversion=6.5.9\nkotlin=1.8.22\nplugin-id=Hot\n");
        IllegalStateException splitEx = assertThrows(IllegalStateException.class,
                () -> RuntimeLayers.openSession(PluginManifest.readManifest(hotJar), merged, getClass().getClassLoader()));
        assertTrue(splitEx.getMessage().contains("REFUSE_SPLIT_RUNTIME"));

        leaseA.close();
        leaseA.close();
        assertNull(clA.libraryLoader);
        assertEquals(0, leaseA.core.activePluginCount());
        clA.close();
    }

    @Test
    void testHashVersionOrdersByHiddenBuildAndHonorsCoreOverride() throws Exception {
        // 提交号以字母开头的新构建必须胜过以数字开头的无 build 旧构建
        assertTrue(PluginManifest.compareVersion("6.5.0-d80912d", 3275, "6.5.0-79ce4d8", 0) > 0);
        assertTrue(PluginManifest.compareVersion("6.5.0-79ce4d8", 0, "6.5.0-d80912d", 3275) < 0);
        // 两个带 build 的哈希构建按 build 单调排序，不受提交号首字符影响
        assertTrue(PluginManifest.compareVersion("6.5.0-123abcd", 3276, "6.5.0-d80912d", 3275) > 0);
        assertTrue(PluginManifest.compareVersion("6.5.0-d80912d", 3275, "6.5.0-123abcd", 3276) < 0);
        // patch 升级始终高于更高 build 的旧 patch 哈希版本
        assertTrue(PluginManifest.compareVersion("6.5.1-0000001", 10, "6.5.0-fffffff", 9999) > 0);
        // 无 build 的两个旧哈希维持原有确定性回退比较
        assertTrue(PluginManifest.compareVersion("6.5.0-79ce4d8", 0, "6.5.0-d80912d", 0) > 0);

        File pluginsDir = tempDir.resolve("hash-plugins").toFile();
        pluginsDir.mkdirs();
        writeManifestJar(new File(pluginsDir, "a-old.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0-79ce4d8\nplugin-id=OldPlugin\n");
        writeManifestJar(new File(pluginsDir, "z-new.jar"),
                "runtime-mode=shared\nseries=6.5\nversion=6.5.0-d80912d\nbuild=3275\nplugin-id=NewPlugin\n");

        PluginManifest.MergedManifest merged = PluginManifest.getOrScan(pluginsDir, "6.5");
        assertEquals("6.5.0-d80912d", merged.version);
        assertEquals(3275, merged.build);

        // core-version 环境变量可显式锁定共享核版本，兼容旧插件 Pre-scan 选错的情况
        java.util.Properties env = new java.util.Properties();
        env.setProperty("core-version", "6.5.0-pinned1");
        PluginManifest mOld = PluginManifest.readManifest(new File(pluginsDir, "a-old.jar"));
        PluginManifest mNew = PluginManifest.readManifest(new File(pluginsDir, "z-new.jar"));
        MockPluginClassLoader clOld = new MockPluginClassLoader(getClass().getClassLoader());
        MockPluginClassLoader clNew = new MockPluginClassLoader(getClass().getClassLoader());
        RuntimeLayers.Session sPinned = RuntimeLayers.openSession(mOld, merged, getClass().getClassLoader(), env);
        RuntimeLayers.Lease leaseOld = sPinned.commit(
                new ModuleLoader.Prepared(Collections.emptyMap(), Collections.emptyMap(), false, 0, 0), clOld);
        assertEquals("6.5.0-pinned1", leaseOld.core.version);
        RuntimeLayers.Session sNew = RuntimeLayers.openSession(mNew, merged, getClass().getClassLoader(), env);
        RuntimeLayers.Lease leaseNew = sNew.commit(
                new ModuleLoader.Prepared(Collections.emptyMap(), Collections.emptyMap(), false, 0, 0), clNew);
        assertEquals("6.5.0-pinned1", leaseNew.core.version);
        leaseNew.close();
        leaseOld.close();
        clNew.close();
        clOld.close();
    }

    @Test
    void testConcurrentDownloadAndSnapshotOfflineFallback() throws Exception {
        byte[] jarBytes = buildTinyJarBytes("hello.txt", "world");
        String realSha = Artifact.sha1(jarBytes);
        String tsName = "demo-1.0.0-20261128.010203-1.jar";
        String metadataXml = "<metadata><versioning><snapshot><timestamp>20261128.010203</timestamp><buildNumber>1</buildNumber></snapshot></versioning></metadata>";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/org/demo/lib/1.0.0/lib-1.0.0.jar", ex -> {
            ex.sendResponseHeaders(200, jarBytes.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(jarBytes); }
        });
        server.createContext("/org/demo/lib/1.0.0/lib-1.0.0.jar.sha1", ex -> {
            byte[] b = realSha.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        server.createContext("/org/demo/demo/1.0.0-SNAPSHOT/maven-metadata.xml", ex -> {
            byte[] b = metadataXml.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        server.createContext("/org/demo/demo/1.0.0-SNAPSHOT/" + tsName, ex -> {
            ex.sendResponseHeaders(200, jarBytes.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(jarBytes); }
        });
        server.createContext("/org/demo/demo/1.0.0-SNAPSHOT/" + tsName + ".sha1", ex -> {
            byte[] b = realSha.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        ModuleLoader.Config cfg = new ModuleLoader.Config(
                baseUrl, baseUrl, tempDir.resolve("libs").toFile(), tempDir.resolve("cache").toFile(),
                false, false
        );
        try {
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Future<File>> futures = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    futures.add(pool.submit(() -> ModuleLoader.resolveArtifact(baseUrl, "org.demo", "lib", "1.0.0", cfg)));
                }
                File first = futures.get(0).get();
                assertTrue(first.isFile());
                for (Future<File> f : futures) {
                    assertEquals(first.getAbsolutePath(), f.get().getAbsolutePath());
                }
            } finally {
                pool.shutdownNow();
            }
            File snap = ModuleLoader.resolveArtifact(baseUrl, "org.demo", "demo", "1.0.0-SNAPSHOT", cfg);
            assertEquals(tsName, snap.getName());
            assertTrue(snap.isFile());
        } finally {
            server.stop(0);
        }
        File offlineSnap = ModuleLoader.resolveArtifact("http://127.0.0.1:1", "org.demo", "demo", "1.0.0-SNAPSHOT", cfg);
        assertEquals(tsName, offlineSnap.getName());
        assertTrue(offlineSnap.isFile());
    }

    @Test
    void testSharedCoreModulesMountOnceAndReuseWarmCacheAcrossRestarts() throws Exception {
        File pluginsDir = tempDir.resolve("shared-plugins").toFile();
        File rawDir = tempDir.resolve("shared-raw").toFile();
        File cacheDir = tempDir.resolve("shared-cache").toFile();
        File libDir = tempDir.resolve("shared-libs").toFile();
        pluginsDir.mkdirs();
        rawDir.mkdirs();

        File pluginJar = new File(pluginsDir, "MultiShared.jar");
        writeManifestJar(pluginJar, "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nbundle=minimal\nkotlin=null\nkotlin-coroutines=null\nplugin-id=MultiShared\nplugin-package=com.multi\n");

        File modA = buildCompiledJarWithCp(new File(rawDir, "mod-a-6.5.0.jar"), null, "taboolib/mod/a/HelperA.java",
                "package taboolib.mod.a; public final class HelperA { public static String value() { return \"from-A\"; } }");
        File modB = buildCompiledJarWithCp(new File(rawDir, "mod-b-6.5.0.jar"), modA, "taboolib/mod/b/CallerB.java",
                "package taboolib.mod.b; public final class CallerB { public static String call() { return taboolib.mod.a.HelperA.value() + \"+B\"; } }");

        Map<String, File> coreRaw = new LinkedHashMap<>();
        coreRaw.put("mod-a", modA);
        coreRaw.put("mod-b", modB);

        ModuleLoader.Config cfg = new ModuleLoader.Config(
                "http://127.0.0.1:1", "http://127.0.0.1:1", libDir, cacheDir, false, false
        );
        ClassLoader parent = ClassLoader.getSystemClassLoader().getParent();
        PluginManifest manifest = PluginManifest.readManifest(pluginJar);

        try (MockPluginClassLoader cl = new MockPluginClassLoader(parent)) {
            RuntimeLayers.Session session = RuntimeLayers.openSession(manifest, PluginManifest.MergedManifest.EMPTY, parent);
            ModuleLoader.Prepared cold = ModuleLoader.prepareFromRawJars(session, Collections.emptyMap(), coreRaw, false, cfg);
            try (RuntimeLayers.Lease lease = session.commit(cold, cl)) {
                assertEquals(2, cold.coreJars.size());
                assertEquals(2, cold.coreRelocatedCount);
                Class<?> callerB = lease.core.classLoader().loadClass("taboolib.mod.b.CallerB");
                assertEquals("from-A+B", callerB.getMethod("call").invoke(null));
            }
        }

        // 温重启：两份共享核心缓存 JAR 均命中，0 次重定位
        RuntimeLoader.resetForTesting();
        try (MockPluginClassLoader clWarm = new MockPluginClassLoader(parent)) {
            RuntimeLayers.Session session = RuntimeLayers.openSession(manifest, PluginManifest.MergedManifest.EMPTY, parent);
            ModuleLoader.Prepared warm = ModuleLoader.prepareFromRawJars(session, Collections.emptyMap(), coreRaw, false, cfg);
            try (RuntimeLayers.Lease lease = session.commit(warm, clWarm)) {
                assertEquals(2, warm.coreJars.size());
                assertEquals(0, warm.coreRelocatedCount);
                Class<?> callerB = lease.core.classLoader().loadClass("taboolib.mod.b.CallerB");
                assertEquals("from-A+B", callerB.getMethod("call").invoke(null));
            }
        }
    }

    @Test
    void testReadCachedManifestRefreshesWhenJarChangesOnDisk() throws Exception {
        File pluginsDir = tempDir.resolve("hot-manifest-plugins").toFile();
        pluginsDir.mkdirs();
        File jar = new File(pluginsDir, "HotDemo.jar");
        writeManifestJar(jar, "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nmodules=common-platform-api\nplugin-id=HotDemo\n");

        PluginManifest first = PluginManifest.readCachedManifest(pluginsDir, jar);
        assertNotNull(first);
        assertEquals("6.5.0", first.version);
        assertEquals(Collections.singleton("common-platform-api"), first.modules);

        // 模拟开发期热重载覆盖 JAR（修改内容和时间戳）
        writeManifestJar(jar, "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nmodules=common-platform-api,bukkit-util\nplugin-id=HotDemo\n");
        jar.setLastModified(System.currentTimeMillis() + 5000L);

        PluginManifest second = PluginManifest.readCachedManifest(pluginsDir, jar);
        assertNotNull(second);
        assertTrue(second.modules.contains("bukkit-util"), "Cached manifest should refresh after JAR is overwritten");
    }

    @Test
    void testCoreMountedDependencyPackagesVisibleToPluginRouterWithoutHijackingServerLibs() throws Exception {
        File serverJar = buildCompiledJarWithCp(
                tempDir.resolve("server-netty.jar").toFile(),
                null,
                "io/netty/buffer/ByteBuf.java",
                "package io.netty.buffer; public class ByteBuf { public static String src() { return \"server\"; } }"
        );
        File pluginOwnRes = tempDir.resolve("plugin-res.jar").toFile();
        writeJarEntry(pluginOwnRes, "config.yml", "owner: plugin\n");

        File lettuceJar = buildCompiledJarWithCp(
                tempDir.resolve("lettuce-sim.jar").toFile(),
                null,
                "io/lettuce/core/RedisURI.java",
                "package io.lettuce.core; public class RedisURI { public static String src() { return \"core-lettuce\"; } }"
        );
        File relocatedPoolJar = buildCompiledJarWithCp(
                tempDir.resolve("pool2-reloc.jar").toFile(),
                null,
                "org/apache/commons/pool2_2_12_1/BaseObject.java",
                "package org.apache.commons.pool2_2_12_1; public class BaseObject { public static String src() { return \"core-pool\"; } }"
        );
        File mrAndResJar = tempDir.resolve("lettuce-extra.jar").toFile();
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(mrAndResJar))) {
            jos.putNextEntry(new JarEntry("io/lettuce/core/meta.properties"));
            jos.write("k=core\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("config.yml"));
            jos.write("owner: core-dep\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/versions/11/io/lettuce/core/mr/MrHelper.class"));
            jos.write(new byte[0]);
            jos.closeEntry();
        }
        File mrRealJar = buildCompiledJarWithCp(
                tempDir.resolve("mr-real.jar").toFile(),
                null,
                "io/lettuce/core/mr/MrHelper.java",
                "package io.lettuce.core.mr; public class MrHelper {}"
        );

        File manifestJar = tempDir.resolve("plugin-manifest.jar").toFile();
        writeManifestJar(manifestJar, "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nplugin-id=LettuceConsumer\n");
        PluginManifest manifest = PluginManifest.readManifest(manifestJar);

        try (URLClassLoader serverParent = new URLClassLoader(new URL[]{serverJar.toURI().toURL()}, null);
             URLClassLoader pluginParent = new URLClassLoader(new URL[]{pluginOwnRes.toURI().toURL()}, serverParent)) {
            MockPluginClassLoader pluginCl = new MockPluginClassLoader(pluginParent);
            RuntimeLayers.Session session = RuntimeLayers.openSession(manifest, null, serverParent);
            ModuleLoader.Prepared emptyPrep = new ModuleLoader.Prepared(
                    Collections.emptyMap(), Collections.emptyMap(), false, 0, 0
            );
            try (RuntimeLayers.Lease lease = session.commit(emptyPrep, pluginCl)) {
                // 模拟 CONST 阶段晚于 Session.commit 挂载未重定位和已重定位的依赖 JAR
                lease.core.shared.addJar(lettuceJar);
                RuntimeLayers.registerCoreDependencyJar(lease.core.classLoader(), lettuceJar);
                lease.core.shared.addJar(relocatedPoolJar);
                RuntimeLayers.registerCoreDependencyJar(lease.core.classLoader(), relocatedPoolJar);
                RuntimeLayers.registerCoreRelocatedPrefix("org.apache.commons.pool2_2_12_1");
                lease.core.shared.addJar(mrAndResJar);
                lease.core.shared.addJar(mrRealJar);
                RuntimeLayers.registerCoreDependencyJar(lease.core.classLoader(), mrAndResJar);

                Class<?> redisUri = pluginCl.loadClass("io.lettuce.core.RedisURI");
                assertSame(lease.core.classLoader(), redisUri.getClassLoader());
                assertEquals("core-lettuce", redisUri.getMethod("src").invoke(null));

                Class<?> poolBase = pluginCl.loadClass("org.apache.commons.pool2_2_12_1.BaseObject");
                assertSame(lease.core.classLoader(), poolBase.getClassLoader());
                assertEquals("core-pool", poolBase.getMethod("src").invoke(null));

                Class<?> mrHelper = pluginCl.loadClass("io.lettuce.core.mr.MrHelper");
                assertSame(lease.core.classLoader(), mrHelper.getClassLoader());

                URL metaUrl = pluginCl.getResource("io/lettuce/core/meta.properties");
                assertNotNull(metaUrl);
                assertTrue(metaUrl.toExternalForm().contains("lettuce-extra.jar"));

                // 未挂载包与根目录资源不被劫持
                Class<?> nettyBuf = pluginCl.loadClass("io.netty.buffer.ByteBuf");
                assertSame(serverParent, nettyBuf.getClassLoader());
                assertEquals("server", nettyBuf.getMethod("src").invoke(null));

                URL cfgUrl = pluginCl.getResource("config.yml");
                assertNotNull(cfgUrl);
                assertTrue(cfgUrl.toExternalForm().contains("plugin-res.jar"));
            }
            // 最后一个持有者退出后，登记表已清理
            String coreId = RuntimeLayers.coreId("6.5");
            assertTrue(taboolib.boot.ClassLoaderBridge.sharedMap("core-dep-packages:" + coreId).isEmpty());
        }
    }

    private File buildCompiledJarWithCp(File outJar, File cpJar, String relJavaPath, String source) throws Exception {
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        Path work = tempDir.resolve("cmp-" + System.nanoTime());
        Path src = work.resolve("src").resolve(relJavaPath);
        Path classes = work.resolve("classes");
        java.nio.file.Files.createDirectories(src.getParent());
        java.nio.file.Files.createDirectories(classes);
        java.nio.file.Files.write(src, source.getBytes(StandardCharsets.UTF_8));
        List<String> args = new ArrayList<>(Arrays.asList("-source", "8", "-target", "8", "-d", classes.toString()));
        if (cpJar != null) {
            args.add("-cp");
            args.add(cpJar.getAbsolutePath());
        }
        args.add(src.toString());
        assertEquals(0, compiler.run(null, null, null, args.toArray(new String[0])));
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(outJar))) {
            java.nio.file.Files.walk(classes).filter(java.nio.file.Files::isRegularFile).forEach(f -> {
                try {
                    String rel = classes.relativize(f).toString().replace('\\', '/');
                    jos.putNextEntry(new JarEntry(rel));
                    jos.write(java.nio.file.Files.readAllBytes(f));
                    jos.closeEntry();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
        }
        return outJar;
    }

    private static final class MockPluginClassLoader extends URLClassLoader {
        ClassLoader libraryLoader;

        MockPluginClassLoader(ClassLoader parent) {
            super(new URL[0], parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            Class<?> c = findLoadedClass(name);
            if (c != null) {
                return c;
            }
            if (libraryLoader != null) {
                try {
                    c = libraryLoader.loadClass(name);
                    if (resolve) {
                        resolveClass(c);
                    }
                    return c;
                } catch (ClassNotFoundException ignored) {
                }
            }
            return super.loadClass(name, resolve);
        }

        @Override
        public URL getResource(String name) {
            if (libraryLoader != null) {
                URL url = libraryLoader.getResource(name);
                if (url != null) {
                    return url;
                }
            }
            return super.getResource(name);
        }
    }

    private static void writeManifestJar(File jarFile, String content) throws Exception {
        writeJarEntry(jarFile, PluginManifest.MANIFEST_PATH, content);
    }

    private static void writeJarEntry(File jarFile, String entryName, String content) throws Exception {
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jarFile))) {
            out.putNextEntry(new JarEntry(entryName));
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }

    private static byte[] buildTinyJarBytes(String entryName, String text) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (JarOutputStream out = new JarOutputStream(baos)) {
            out.putNextEntry(new JarEntry(entryName));
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return baos.toByteArray();
    }
}

package taboolib.common.env;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import taboolib.boot.MavenRepository.Artifact;
import taboolib.common.runtime.PluginContext;
import taboolib.common.runtime.ScopedContext;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证收口后的 {@link RuntimeEnvDependency}（基于 {@code taboolib.boot.MavenRepository} + {@code :common:common-core} ASM 9，零 jar-relocator / Gson）：
 * 1. 同时兼容标准 {@code g:a:v[:cls][@ext]} 与旧版 Aether {@code g:a:ext[:cls]:v} 坐标；
 * 2. 真实 HTTP 仓库完整解析父 POM 传递依赖、{@code excludes} 排除、{@code ignoreException} 与防重复挂载；
 * 3. 统一 ASM 9 重定位真正重写字节码包名并原子落盘复用；
 * 4. 共享核模式下优先隔离挂载到当前活跃插件的 {@code PluginContext.pluginClassLoader}，双插件互不污染。
 */
public class RuntimeEnvDependencyTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        RuntimeEnvDependency.clearCacheForTesting();
    }

    @Test
    void testCoordinateParsingSupportsStandardAndLegacyAetherFormats() {
        Artifact std = RuntimeEnvDependency.parseCoordinate("!org.example:demo:1.0");
        assertEquals("org.example", std.group);
        assertEquals("demo", std.name);
        assertEquals("1.0", std.version);
        assertEquals("jar", std.ext);
        assertNull(std.classifier);

        Artifact aether4 = RuntimeEnvDependency.parseCoordinate("org.example:demo:zip:1.0");
        assertEquals("org/example/demo/1.0/demo-1.0.zip", aether4.path());

        Artifact aether5 = RuntimeEnvDependency.parseCoordinate("org.example:demo:zip:all:1.0");
        assertEquals("org/example/demo/1.0/demo-1.0-all.zip", aether5.path());

        Artifact gradle = RuntimeEnvDependency.parseCoordinate("io.netty:netty-transport-native-epoll:4.1.115.Final:linux-x86_64@jar");
        assertEquals("linux-x86_64", gradle.classifier);
        assertEquals("4.1.115.Final", gradle.version);
    }

    @Test
    void testTransitiveResolutionExcludesIgnoreExceptionAndAsm9AtomicRelocation() throws Throwable {
        byte[] rootJar = buildClassJar("org/a/Demo", "root-env.txt", "root");
        byte[] keptJar = buildTinyJar("kept-env.txt", "kept");
        byte[] excludedJar = buildTinyJar("excluded-env.txt", "excluded");

        String parentPom = "<project><modelVersion>4.0.0</modelVersion>"
                + "<groupId>org.envdemo</groupId><artifactId>parent</artifactId><version>1.0</version><packaging>pom</packaging>"
                + "<properties><kept.ver>2.0</kept.ver></properties></project>";
        String rootPom = "<project><modelVersion>4.0.0</modelVersion>"
                + "<parent><groupId>org.envdemo</groupId><artifactId>parent</artifactId><version>1.0</version></parent>"
                + "<groupId>org.envdemo</groupId><artifactId>root</artifactId><version>1.0</version>"
                + "<dependencies>"
                + "<dependency><groupId>org.envdemo</groupId><artifactId>kept</artifactId><version>${kept.ver}</version></dependency>"
                + "<dependency><groupId>org.envdemo</groupId><artifactId>dropped</artifactId><version>3.0</version></dependency>"
                + "</dependencies></project>";
        String keptPom = "<project><modelVersion>4.0.0</modelVersion><groupId>org.envdemo</groupId><artifactId>kept</artifactId><version>2.0</version></project>";
        String droppedPom = "<project><modelVersion>4.0.0</modelVersion><groupId>org.envdemo</groupId><artifactId>dropped</artifactId><version>3.0</version></project>";

        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("/org/envdemo/parent/1.0/parent-1.0.pom", parentPom.getBytes(StandardCharsets.UTF_8));
        files.put("/org/envdemo/root/1.0/root-1.0.pom", rootPom.getBytes(StandardCharsets.UTF_8));
        files.put("/org/envdemo/root/1.0/root-1.0.jar", rootJar);
        files.put("/org/envdemo/kept/2.0/kept-2.0.pom", keptPom.getBytes(StandardCharsets.UTF_8));
        files.put("/org/envdemo/kept/2.0/kept-2.0.jar", keptJar);
        files.put("/org/envdemo/dropped/3.0/dropped-3.0.pom", droppedPom.getBytes(StandardCharsets.UTF_8));
        files.put("/org/envdemo/dropped/3.0/dropped-3.0.jar", excludedJar);

        HttpServer server = startServer(files);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        try (URLClassLoader isolated = new URLClassLoader(new URL[0], getClass().getClassLoader())) {
            PluginContext ctx = new PluginContext("EnvDemo", "1.0", tempDir.toFile(), null, isolated, new Object());
            File libDir = tempDir.resolve("libraries").toFile();
            RuntimeEnvDependency envDep = new RuntimeEnvDependency();

            // 1. 传递解析 + excludes 排除 dropped
            ScopedContext.runWith(ctx, () -> {
                try {
                    envDep.loadDependency(
                            "org.envdemo:root:1.0", libDir, Collections.emptyList(), baseUrl,
                            true, false, true, Arrays.asList(DependencyScope.RUNTIME, DependencyScope.COMPILE),
                            true, Collections.singletonList("org.envdemo:dropped")
                    );
                } catch (Throwable ex) {
                    throw new RuntimeException(ex);
                }
            });
            assertNotNull(isolated.getResource("root-env.txt"));
            assertNotNull(isolated.getResource("kept-env.txt"));
            assertNull(isolated.getResource("excluded-env.txt"), "Excluded transitive artifact must not be mounted");

            // 2. ignoreException = true 遇 404 不抛异常；false 则严格抛出
            assertDoesNotThrow(() -> ScopedContext.runWith(ctx, () -> {
                try {
                    envDep.loadDependency(
                            "org.envdemo:missing:9.9", libDir, Collections.emptyList(), baseUrl,
                            true, true, false, Collections.singletonList(DependencyScope.RUNTIME), true, Collections.emptyList()
                    );
                } catch (Throwable ex) {
                    throw new RuntimeException(ex);
                }
            }));
            assertThrows(Throwable.class, () -> ScopedContext.runWith(ctx, () -> {
                try {
                    envDep.loadDependency(
                            "org.envdemo:missing:9.9", libDir, Collections.emptyList(), baseUrl,
                            true, false, false, Collections.singletonList(DependencyScope.RUNTIME), true, Collections.emptyList()
                    );
                } catch (Throwable ex) {
                    throw new RuntimeException(ex);
                }
            }));
            ctx.close();

            // 3. 统一 ASM 9 重定位：真实重写 org/a/Demo -> org/b/Demo、无 .part 残留且二次调用命中缓存
            File rawRoot = new File(libDir, "org/envdemo/root/1.0/root-1.0.jar");
            File rel = RuntimeEnvDependency.relocateJar(rawRoot, Collections.singletonList(new JarRelocation("org.a", "org.b")));
            assertTrue(rel.isFile() && rel.length() > 0);
            try (JarFile jf = new JarFile(rel)) {
                assertNotNull(jf.getJarEntry("org/b/Demo.class"), "ASM 9 relocator must rewrite org/a/Demo to org/b/Demo");
                assertNull(jf.getJarEntry("org/a/Demo.class"), "Original package entry must be relocated away");
            }
            File relAgain = RuntimeEnvDependency.relocateJar(rawRoot, Collections.singletonList(new JarRelocation("org.a", "org.b")));
            assertEquals(rel.getAbsolutePath(), relAgain.getAbsolutePath());
            String[] parts = rel.getParentFile().list((d, n) -> n.endsWith(".part"));
            assertTrue(parts == null || parts.length == 0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void testScopedPluginContextMountsDependenciesIntoActivePluginClassLoader() throws Throwable {
        byte[] alphaLib = buildClassJar("com/third/AlphaOnly", "alpha-only.txt", "a");
        Map<String, byte[]> files = Collections.singletonMap("/org/scoped/dep/1.0/dep-1.0.jar", alphaLib);
        HttpServer server = startServer(files);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        try (URLClassLoader clA = new URLClassLoader(new URL[0], getClass().getClassLoader());
             URLClassLoader clB = new URLClassLoader(new URL[0], getClass().getClassLoader())) {
            PluginContext ctxA = new PluginContext("PluginA", "1.0", tempDir.toFile(), null, clA, new Object());
            PluginContext ctxB = new PluginContext("PluginB", "1.0", tempDir.toFile(), null, clB, new Object());
            File libDir = tempDir.resolve("scoped-libs").toFile();
            RuntimeEnvDependency envDep = new RuntimeEnvDependency();

            ScopedContext.runWith(ctxA, () -> {
                try {
                    envDep.loadDependency("org.scoped:dep:1.0", libDir, Collections.emptyList(), baseUrl, true, false, false, Collections.emptyList());
                } catch (Throwable ex) {
                    throw new RuntimeException(ex);
                }
            });

            // 仅挂载进 PluginA 的 ClassLoader，PluginB 不可见且 test() 判定准确隔离
            assertNotNull(clA.getResource("alpha-only.txt"));
            assertNull(clB.getResource("alpha-only.txt"));
            assertTrue(ScopedContext.callWith(ctxA, () -> envDep.test("com.third.AlphaOnly")));
            assertFalse(ScopedContext.callWith(ctxB, () -> envDep.test("com.third.AlphaOnly")));

            // PluginB 独立加载同一坐标时不会被 PluginA 的去重记录跳过
            ScopedContext.runWith(ctxB, () -> {
                try {
                    envDep.loadDependency("org.scoped:dep:1.0", libDir, Collections.emptyList(), baseUrl, true, false, false, Collections.emptyList());
                } catch (Throwable ex) {
                    throw new RuntimeException(ex);
                }
            });
            assertNotNull(clB.getResource("alpha-only.txt"));
            assertTrue(ScopedContext.callWith(ctxB, () -> envDep.test("com.third.AlphaOnly")));

            ctxA.close();
            ctxB.close();
        } finally {
            server.stop(0);
        }
    }

    @RuntimeDependencies({
            @RuntimeDependency(value = "org.sibling:missing:1.0", transitive = false),
            @RuntimeDependency(value = "org.sibling:present:1.0", test = "com.sibling.Present", transitive = false)
    })
    static class PartialFailureHolder {
    }

    @Test
    void testChildContextInheritsHostEnvAndLoadsRemainingSiblingDependencies() throws Throwable {
        byte[] presentLib = buildClassJar("com/sibling/Present", "sibling-present.txt", "ok");
        Map<String, byte[]> files = Collections.singletonMap("/org/sibling/present/1.0/present-1.0.jar", presentLib);
        HttpServer server = startServer(files);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        File libDir = tempDir.resolve("inherited-libs").toFile();

        // 宿主 JAR 带 META-INF/taboolib/env.properties，子上下文（模拟轻插件）不带 env.properties
        String envProps = "repo-central=" + baseUrl + "\nfile-libs=" + libDir.getAbsolutePath().replace("\\", "/") + "\n";
        File hostJar = tempDir.resolve("host-env.jar").toFile();
        java.nio.file.Files.write(hostJar.toPath(), buildTinyJar("META-INF/taboolib/env.properties", envProps));

        try (URLClassLoader hostCl = new URLClassLoader(new URL[]{hostJar.toURI().toURL()}, getClass().getClassLoader());
             URLClassLoader childCl = new URLClassLoader(new URL[0], getClass().getClassLoader())) {
            PluginContext hostCtx = new PluginContext("Host", "1.0", tempDir.toFile(), hostJar, hostCl, new Object());
            PluginContext childCtx = new PluginContext("ChildLight", "1.0", tempDir.toFile(), null, childCl, new Object()).parent(hostCtx);
            RuntimeEnvDependency envDep = new RuntimeEnvDependency();

            org.tabooproject.reflex.ReflexClass holder = org.tabooproject.reflex.ReflexClass.Companion.of(PartialFailureHolder.class);
            Throwable thrown = assertThrows(Throwable.class, () -> ScopedContext.runWith(childCtx, () -> {
                try {
                    envDep.loadDependency(holder);
                } catch (Throwable ex) {
                    throw new RuntimeException(ex);
                }
            }));
            assertNotNull(thrown);
            // 尽管第一个依赖 404，子上下文仍继承了宿主私有仓库并成功装载了第二个兄弟依赖
            assertNotNull(childCl.getResource("sibling-present.txt"));
            assertTrue(ScopedContext.callWith(childCtx, () -> envDep.test("com.sibling.Present")));

            childCtx.close();
            hostCtx.close();
        } finally {
            server.stop(0);
        }
    }

    private static HttpServer startServer(Map<String, byte[]> files) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] body = files.get(ex.getRequestURI().getPath());
            if (body != null) {
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            } else {
                ex.sendResponseHeaders(404, -1);
            }
            ex.close();
        });
        server.start();
        return server;
    }

    private static byte[] buildClassJar(String internalName, String markerName, String markerContent) throws Exception {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        cw.visitEnd();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (JarOutputStream jos = new JarOutputStream(baos)) {
            jos.putNextEntry(new JarEntry(internalName + ".class"));
            jos.write(cw.toByteArray());
            jos.closeEntry();
            jos.putNextEntry(new JarEntry(markerName));
            jos.write(markerContent.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static byte[] buildTinyJar(String entryName, String content) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (JarOutputStream jos = new JarOutputStream(baos)) {
            jos.putNextEntry(new JarEntry(entryName));
            jos.write(content.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return baos.toByteArray();
    }
}

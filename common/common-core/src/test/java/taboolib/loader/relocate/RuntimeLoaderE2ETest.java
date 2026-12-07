package taboolib.loader.relocate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.*;
import taboolib.boot.PluginManifest;
import taboolib.loader.*;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.jar.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code :common:common-core}（{@code taboolib.loader} + {@code taboolib.loader.relocate}）联合端到端测试：
 * 1. 双独立 child-first PluginClassLoader 共享固定 {@code DepsLayer}（{@code taboolib.deps.*}）与全量 {@code CoreLayer}（{@code taboolib.*}）；
 * 2. 共享依赖与核心模块全服首次各重定位 1 次，第二插件 0 次重定位直接复用；
 * 3. 双插件业务类依靠 {@code MethodHandles.lookup().lookupClass()} 在脱栈后台线程精准路由到各自 {@code PluginContext}；
 * 4. 温启动命中磁盘缓存 0 次重定位；卸载首插件 A 后其 {@code PluginClassLoader} 完整 GC 回收且 B 正常存活；
 * 5. Multi-Release JAR 重定位与 {@code Multi-Release: true} 保留。
 */
public class RuntimeLoaderE2ETest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        RuntimeLoader.resetForTesting();
    }

    static final class MockPluginClassLoader extends URLClassLoader {
        @SuppressWarnings("unused")
        private ClassLoader libraryLoader;

        MockPluginClassLoader(URL[] urls, ClassLoader parent, ClassLoader libraryLoader) {
            super(urls, parent);
            this.libraryLoader = libraryLoader;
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
    void testDualPluginSharedDepsCoreInlineRoutingWarmCacheAndUnloadGc() throws Exception {
        File pluginsDir = tempDir.resolve("plugins").toFile();
        File rawDir = tempDir.resolve("raw").toFile();
        File cacheDir = tempDir.resolve("cache").toFile();
        File libDir = tempDir.resolve("libraries").toFile();
        pluginsDir.mkdirs();
        rawDir.mkdirs();

        File rawDepJar = buildRawDepJar(new File(rawDir, "fake-dep-1.8.22.jar"));
        File rawCoreJar = buildRawCoreJar(new File(rawDir, "fake-core-6.5.0.jar"));

        File pluginAJar = buildPluginJarWithCaller(new File(pluginsDir, "Alpha.jar"), "Alpha", "com.alpha");
        File pluginBJar = buildPluginJarWithCaller(new File(pluginsDir, "Beta.jar"), "Beta", "com.beta");

        ModuleLoader.Config cfg = new ModuleLoader.Config(
                "http://127.0.0.1:1", "http://127.0.0.1:1",
                libDir, cacheDir, false, false
        );

        ClassLoader serverParent = ClassLoader.getSystemClassLoader().getParent();
        Map<String, File> depRaw = Collections.singletonMap("fake-dep", rawDepJar);
        Map<String, File> coreRaw = Collections.singletonMap("fake-core", rawCoreJar);

        MockPluginClassLoader clA = new MockPluginClassLoader(new URL[]{pluginAJar.toURI().toURL()}, serverParent, null);
        MockPluginClassLoader clB = new MockPluginClassLoader(new URL[]{pluginBJar.toURI().toURL()}, serverParent, null);

        PluginManifest.MergedManifest merged = PluginManifest.getOrScan(pluginsDir, "6.5");
        RuntimeLayers.Session sA = RuntimeLayers.openSession(PluginManifest.readManifest(pluginAJar), merged, serverParent);
        ModuleLoader.Prepared prepA = ModuleLoader.prepareFromRawJars(sA, depRaw, coreRaw, false, cfg);
        RuntimeLayers.Lease leaseA = sA.commit(prepA, clA);
        assertEquals(1, prepA.depRelocatedCount);
        assertEquals(1, prepA.coreRelocatedCount);

        RuntimeLayers.Session sB = RuntimeLayers.openSession(PluginManifest.readManifest(pluginBJar), merged, serverParent);
        ModuleLoader.Prepared prepB = ModuleLoader.prepareFromRawJars(sB, depRaw, coreRaw, false, cfg);
        RuntimeLayers.Lease leaseB = sB.commit(prepB, clB);
        assertEquals(0, prepB.depRelocatedCount, "Second plugin reuses shared DepsLayer");
        assertEquals(0, prepB.coreRelocatedCount, "Second plugin reuses shared CoreLayer");

        // 跨插件共享同一 DepsLayer（taboolib.deps.*）与 CoreLayer（taboolib.*）Class<?>
        assertSame(clA.loadClass("taboolib.deps.kotlin.FakeStdlib"), clB.loadClass("taboolib.deps.kotlin.FakeStdlib"));
        Class<?> coreCtxA = clA.loadClass("taboolib.common.runtime.PluginContext");
        Class<?> coreCtxB = clB.loadClass("taboolib.common.runtime.PluginContext");
        assertSame(coreCtxA, coreCtxB);

        // 在完全脱栈后台线程验证双插件内联上下文路由
        Object ctxB = coreCtxB.getConstructor(String.class).newInstance("Beta");
        coreCtxB.getMethod("register", ClassLoader.class, coreCtxB).invoke(null, clB, ctxB);
        Class<?> callerB = clB.loadClass("com.beta.Caller");

        String resA = runPluginAAndUnregister(clA, coreCtxA);
        assertEquals("Alpha|Alpha:true:5", resA);
        CompletableFuture<String> outB = CompletableFuture.supplyAsync(() -> invokeStaticString(callerB, "runAll"));
        assertEquals("Beta|Beta:true:5", outB.get());

        // 卸载插件 A 后验证其 CL 完整 GC 回收且 B 持续运行
        WeakReference<ClassLoader> clARef = new WeakReference<>(clA);
        leaseA.close();
        clA.close();
        clA = null; leaseA = null; sA = null; coreCtxA = null;

        for (int i = 0; i < 12 && clARef.get() != null; i++) {
            System.gc();
            Thread.sleep(25);
        }
        assertNull(clARef.get(), "Unloaded plugin A ClassLoader must be GC-eligible");
        assertEquals("Beta|Beta:true:5", invokeStaticString(callerB, "runAll"));

        coreCtxB.getMethod("unregister", ClassLoader.class).invoke(null, clB);
        leaseB.close();
        clB.close();

        // 温重启：命中磁盘缓存，DepsLayer / CoreLayer 全部 0 次重定位
        RuntimeLoader.resetForTesting();
        MockPluginClassLoader warmCl = new MockPluginClassLoader(new URL[]{pluginAJar.toURI().toURL()}, serverParent, null);
        RuntimeLayers.Session warmSession = RuntimeLayers.openSession(PluginManifest.readManifest(pluginAJar), PluginManifest.MergedManifest.EMPTY, serverParent);
        ModuleLoader.Prepared warmPrep = ModuleLoader.prepareFromRawJars(warmSession, depRaw, coreRaw, false, cfg);
        try (RuntimeLayers.Lease ignored = warmSession.commit(warmPrep, warmCl)) {
            assertEquals(0, warmPrep.depRelocatedCount);
            assertEquals(0, warmPrep.coreRelocatedCount);
        }
        warmCl.close();
    }

    @Test
    void testMultiReleaseJarRelocationPreservesManifestAndEntries() throws Exception {
        File rawMr = tempDir.resolve("mr-raw.jar").toFile();
        File relocMr = tempDir.resolve("mr-reloc.jar").toFile();
        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        mf.getMainAttributes().putValue("Multi-Release", "true");
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(rawMr), mf)) {
            ClassWriter cw8 = new ClassWriter(0);
            cw8.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "com/mrdemo/Foo", null, "java/lang/Object", null);
            cw8.visitEnd();
            jos.putNextEntry(new JarEntry("com/mrdemo/Foo.class"));
            jos.write(cw8.toByteArray());
            jos.closeEntry();

            ClassWriter cw17 = new ClassWriter(0);
            cw17.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/mrdemo/Foo", null, "java/lang/Object", null);
            cw17.visitEnd();
            jos.putNextEntry(new JarEntry("META-INF/versions/17/com/mrdemo/Foo.class"));
            jos.write(cw17.toByteArray());
            jos.closeEntry();
        }
        JarRelocator.relocatePrefixPairs(rawMr, relocMr, Arrays.asList("com.mrdemo", "com.reloc.mrdemo"));
        try (JarFile jf = new JarFile(relocMr)) {
            assertEquals("true", jf.getManifest().getMainAttributes().getValue("Multi-Release"));
            assertNotNull(jf.getJarEntry("com/reloc/mrdemo/Foo.class"));
            assertNotNull(jf.getJarEntry("META-INF/versions/17/com/reloc/mrdemo/Foo.class"));
        }
    }

    private static String runPluginAAndUnregister(ClassLoader clA, Class<?> l2CtxA) throws Exception {
        Object ctxA = l2CtxA.getConstructor(String.class).newInstance("Alpha");
        l2CtxA.getMethod("register", ClassLoader.class, l2CtxA).invoke(null, clA, ctxA);
        final Class<?> callerA = clA.loadClass("com.alpha.Caller");
        try {
            return CompletableFuture.supplyAsync(() -> invokeStaticString(callerA, "runAll")).get();
        } finally {
            l2CtxA.getMethod("unregister", ClassLoader.class).invoke(null, clA);
        }
    }

    private static String invokeStaticString(Class<?> cls, String name) {
        try {
            Method m = cls.getMethod(name);
            return (String) m.invoke(null);
        } catch (Throwable ex) {
            throw new RuntimeException(ex);
        }
    }

    private static File buildRawDepJar(File out) throws Exception {
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(out))) {
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "kotlin/FakeStdlib", null, "java/lang/Object", null);
            cw.visitEnd();
            jos.putNextEntry(new JarEntry("kotlin/FakeStdlib.class"));
            jos.write(cw.toByteArray());
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/FAKE.SF"));
            jos.write("sig".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return out;
    }

    private static File buildRawCoreJar(File out) throws Exception {
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        Path work = out.toPath().getParent().resolve("core-src-" + System.nanoTime());
        Path srcRoot = work.resolve("src");
        Path outRoot = work.resolve("classes");
        java.nio.file.Files.createDirectories(srcRoot.resolve("taboolib/common/runtime"));
        java.nio.file.Files.createDirectories(srcRoot.resolve("taboolib/common/platform/function"));
        java.nio.file.Files.createDirectories(outRoot);

        Path ctxJava = srcRoot.resolve("taboolib/common/runtime/PluginContext.java");
        java.nio.file.Files.write(ctxJava, (
                "package taboolib.common.runtime;\n"
                        + "import java.util.WeakHashMap;\n"
                        + "public final class PluginContext {\n"
                        + "    private static final WeakHashMap<ClassLoader, PluginContext> REG = new WeakHashMap<>();\n"
                        + "    public final String id;\n"
                        + "    public PluginContext(String id) { this.id = id; }\n"
                        + "    public static synchronized void register(ClassLoader cl, PluginContext ctx) { REG.put(cl, ctx); }\n"
                        + "    public static synchronized void unregister(ClassLoader cl) { REG.remove(cl); }\n"
                        + "    public static synchronized PluginContext of(Class<?> caller) { return REG.get(caller.getClassLoader()); }\n"
                        + "}\n"
        ).getBytes(StandardCharsets.UTF_8));

        Path pluginKtJava = srcRoot.resolve("taboolib/common/platform/function/PluginKt.java");
        java.nio.file.Files.write(pluginKtJava, (
                "package taboolib.common.platform.function;\n"
                        + "import taboolib.common.runtime.PluginContext;\n"
                        + "public final class PluginKt {\n"
                        + "    public static String getPluginId(PluginContext ctx) { return ctx.id; }\n"
                        + "}\n"
        ).getBytes(StandardCharsets.UTF_8));

        Path execKtJava = srcRoot.resolve("taboolib/common/platform/function/ExecutorKt.java");
        java.nio.file.Files.write(execKtJava, (
                "package taboolib.common.platform.function;\n"
                        + "import taboolib.common.runtime.PluginContext;\n"
                        + "public final class ExecutorKt {\n"
                        + "    public static String submit(boolean async, long delay, PluginContext ctx) { return ctx.id + \":\" + async + \":\" + delay; }\n"
                        + "}\n"
        ).getBytes(StandardCharsets.UTF_8));

        int rc = compiler.run(null, null, null, "-source", "8", "-target", "8", "-d", outRoot.toString(),
                ctxJava.toString(), pluginKtJava.toString(), execKtJava.toString());
        assertEquals(0, rc);

        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(out))) {
            java.nio.file.Files.walk(outRoot).filter(java.nio.file.Files::isRegularFile).forEach(f -> {
                try {
                    String rel = outRoot.relativize(f).toString().replace('\\', '/');
                    jos.putNextEntry(new JarEntry(rel));
                    jos.write(java.nio.file.Files.readAllBytes(f));
                    jos.closeEntry();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
        }
        return out;
    }

    private static File buildPluginJarWithCaller(File out, String pluginId, String pkg) throws Exception {
        String callerInternal = pkg.replace('.', '/') + "/Caller";
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(out))) {
            jos.putNextEntry(new JarEntry(PluginManifest.MANIFEST_PATH));
            String m = "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nbundle=minimal\nkotlin=1.8.22\nkotlin-coroutines=null\n"
                    + "plugin-id=" + pluginId + "\nplugin-package=" + pkg + "\n";
            jos.write(m.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();

            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
            cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, callerInternal, null, "java/lang/Object", null);
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "runAll", "()Ljava/lang/String;", null, null);
            mv.visitCode();
            mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles$Lookup;", false);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles$Lookup", "lookupClass", "()Ljava/lang/Class;", false);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/runtime/PluginContext", "of", "(Ljava/lang/Class;)Ltaboolib/common/runtime/PluginContext;", false);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/platform/function/PluginKt", "getPluginId", "(Ltaboolib/common/runtime/PluginContext;)Ljava/lang/String;", false);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
            mv.visitLdcInsn("|");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitLdcInsn(5L);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles$Lookup;", false);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles$Lookup", "lookupClass", "()Ljava/lang/Class;", false);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/runtime/PluginContext", "of", "(Ljava/lang/Class;)Ltaboolib/common/runtime/PluginContext;", false);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/platform/function/ExecutorKt", "submit", "(ZJLtaboolib/common/runtime/PluginContext;)Ljava/lang/String;", false);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            cw.visitEnd();
            jos.putNextEntry(new JarEntry(callerInternal + ".class"));
            jos.write(cw.toByteArray());
            jos.closeEntry();
        }
        return out;
    }
}

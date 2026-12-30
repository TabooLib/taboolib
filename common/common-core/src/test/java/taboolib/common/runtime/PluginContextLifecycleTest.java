package taboolib.common.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import taboolib.common.runtime.kernel.KernelHostHandler;
import taboolib.loader.ModuleLoader;
import taboolib.common.TabooLib;
import taboolib.common.runtime.kernel.KernelHooks;

import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code :common:common-core} 极简微内核单元测试：
 * 覆盖上下文生命周期与并发关闭、{@link ScopedContext} 嵌套栈与 Fail-Fast、
 * {@link KernelHooks} 宿主交接、Multi-Release 前缀解析及基础设置。
 */
public class PluginContextLifecycleTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        KernelHooks.resetForTesting();
    }

    private PluginContext newContext(String id) {
        return new PluginContext(
                id, "1.0.0", tempDir.toFile(), null, getClass().getClassLoader(), new Object()
        );
    }

    @Test
    void testRegisterCloseableAfterCloseClosesImmediately() {
        PluginContext ctx = newContext("TestPlugin");
        AtomicInteger closeCalls = new AtomicInteger(0);

        assertEquals("TestPlugin", ctx.getPluginId());
        assertEquals("1.0.0", ctx.getPluginVersion());

        ctx.close();
        assertTrue(ctx.isClosed());

        ctx.registerCloseable(closeCalls::incrementAndGet);
        ctx.close();

        assertEquals(1, closeCalls.get(), "Resource registered after close() must be closed immediately exactly once");
    }

    @Test
    void testRegisterCloseableOnceIsIdempotentAndDoesNotCollideWithContextData() {
        PluginContext ctx = newContext("OncePlugin");
        ContextKey<String> key = ContextKey.of("test.once.state");
        ctx.put(key, "payload");

        AtomicInteger calls = new AtomicInteger(0);
        assertTrue(ctx.registerCloseableOnce(key, calls::incrementAndGet));
        assertFalse(ctx.registerCloseableOnce(key, calls::incrementAndGet));
        assertFalse(ctx.registerCloseableOnce(key, null));
        assertEquals(1, ctx.getCloseableCount());
        assertEquals("payload", ctx.get(key));

        ctx.close();
        assertEquals(1, calls.get(), "registerCloseableOnce must invoke the registered closeable exactly once");

        AtomicInteger afterCloseCalls = new AtomicInteger(0);
        assertFalse(ctx.registerCloseableOnce(key, afterCloseCalls::incrementAndGet));
        assertEquals(1, afterCloseCalls.get(), "registerCloseableOnce on a closed context must close immediately");
    }

    @Test
    void testCloseableHighWaterMarkLogsWarningWithExponentialBackoff() {
        Logger logger = Logger.getLogger("TabooLib");
        List<String> warnings = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel() == Level.WARNING && record.getMessage() != null) {
                    warnings.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        PluginContext ctx = newContext("HighWaterPlugin");
        try {
            AutoCloseable dominant = () -> {};
            for (int i = 0; i < 600; i++) {
                ctx.registerCloseable(i == 511 ? () -> {} : dominant);
            }
            assertTrue(warnings.get(0).contains(dominant.getClass().getName() + "=511"));
            assertEquals(599, ctx.topCloseableSources(1).get(dominant.getClass().getName()));
            assertEquals(1, warnings.size(), "High-water warning must fire once at 512 and back off to 2048");
            assertTrue(warnings.get(0).contains("HighWaterPlugin"));
            assertTrue(warnings.get(0).contains("512"));
            assertTrue(warnings.get(0).contains("PluginContextLifecycleTest"));
        } finally {
            ctx.close();
            logger.removeHandler(handler);
        }
    }

    @Test
    void testRegisterCloseableDetachesInO1PreservesLifoAndReleasesReferences() throws Exception {
        PluginContext ctx = newContext("DetachPlugin");
        List<String> closedOrder = new ArrayList<>();

        AutoCloseable r1 = ctx.registerCloseable(() -> closedOrder.add("r1"));
        AutoCloseable r2 = ctx.registerCloseable(() -> closedOrder.add("r2"));
        byte[][] holder = new byte[][]{new byte[4096]};
        WeakReference<byte[]> payloadRef = new WeakReference<>(holder[0]);
        AutoCloseable r3 = ctx.registerCloseable(() -> {
            byte[] data = holder[0];
            if (data != null && data.length > 0) {
                closedOrder.add("r3");
            }
        });
        holder[0] = null;
        AutoCloseable r4 = ctx.registerCloseable(() -> closedOrder.add("r4"));

        assertEquals(4, ctx.getCloseableCount());
        // 摘除中间节点 r3（并重复摘除验证幂等），不应触发其回调
        r3.close();
        r3.close();
        assertEquals(3, ctx.getCloseableCount());
        assertTrue(closedOrder.isEmpty(), "Detaching registration handle must not invoke target closeable");

        // 摘除后捕获对象在上下文仍打开时必须可被 GC 回收
        r3 = null;
        for (int i = 0; i < 12 && payloadRef.get() != null; i++) {
            System.gc();
            Thread.sleep(25);
        }
        assertNull(payloadRef.get(), "Detached closeable closure must become GC-eligible immediately");

        // 摘除尾节点 r4 与头节点 r1，仅剩 r2；关闭上下文仅执行 r2
        r4.close();
        r1.close();
        assertEquals(1, ctx.getCloseableCount());
        ctx.close();
        assertEquals(0, ctx.getCloseableCount());
        assertEquals(List.of("r2"), closedOrder);
        // close() 后再次调用旧句柄必须安全幂等
        r2.close();

        // LIFO 顺序校验
        PluginContext lifoCtx = newContext("LifoPlugin");
        List<String> order = new ArrayList<>();
        lifoCtx.registerCloseable(() -> order.add("first"));
        lifoCtx.registerCloseable(() -> order.add("second"));
        lifoCtx.registerCloseable(() -> order.add("third"));
        lifoCtx.close();
        assertEquals(List.of("third", "second", "first"), order);
    }

    @Test
    void testConcurrentRegisterCloseableWithCloseNeverDropsOrDoubleClosesResources() throws Exception {
        PluginContext ctx = newContext("ConcurrentPlugin");
        int threads = 8;
        int perThread = 50;
        List<AtomicInteger> counters = new ArrayList<>(threads * perThread);
        for (int i = 0; i < threads * perThread; i++) {
            counters.add(new AtomicInteger(0));
        }

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int base = t * perThread;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                    } catch (InterruptedException ignored) {
                    }
                    for (int i = 0; i < perThread; i++) {
                        final AtomicInteger counter = counters.get(base + i);
                        ctx.registerCloseable(counter::incrementAndGet);
                    }
                }));
            }
            ready.await();
            go.countDown();
            Thread.sleep(2);
            ctx.close();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertTrue(ctx.isClosed());
        for (int i = 0; i < counters.size(); i++) {
            assertEquals(1, counters.get(i).get(), "Resource #" + i + " must be closed exactly once without loss");
        }
    }

    @Test
    void testScopedContextNestingAndFailFastWithoutContext() {
        assertNull(ScopedContext.currentOrNull());
        assertThrows(MissingPluginContextException.class, TabooLib::activeContext);

        PluginContext a = newContext("Alpha");
        PluginContext b = newContext("Beta");
        String inner = ScopedContext.callWith(a, () -> {
            assertSame(a, TabooLib.activeContext());
            String nested = ScopedContext.callWith(b, () -> {
                assertSame(b, TabooLib.activeContext());
                return TabooLib.activeContext().getPluginId();
            });
            assertSame(a, TabooLib.activeContext());
            return nested + ":" + TabooLib.activeContext().getPluginId();
        });
        assertEquals("Beta:Alpha", inner);
        assertNull(ScopedContext.currentOrNull());
        a.close();
        b.close();
    }

    @Test
    void testKernelHooksHostHandoff() {
        List<String> events = new ArrayList<>();
        KernelHooks.registerKernelHandler(new KernelHostHandler() {
            @Override public String id() { return "test-injector"; }
            @Override public void onKernelStart(PluginContext host) { events.add("start:" + host.getPluginId()); }
            @Override public void onHostHandoff(PluginContext oldHost, PluginContext newHost) {
                events.add("handoff:" + oldHost.getPluginId() + "->" + newHost.getPluginId());
            }
            @Override public void onKernelStop(PluginContext lastHost) { events.add("stop:" + lastHost.getPluginId()); }
        });

        PluginContext a = newContext("Alpha");
        PluginContext b = newContext("Beta");

        KernelHooks.onPluginAttach(a);
        KernelHooks.onPluginAttach(b);
        assertEquals(2, KernelHooks.activePluginCount());
        assertSame(a, KernelHooks.getCurrentHost());

        KernelHooks.onPluginDetach(a);
        assertEquals(1, KernelHooks.activePluginCount());
        assertSame(b, KernelHooks.getCurrentHost());

        KernelHooks.onPluginDetach(b);
        assertEquals(0, KernelHooks.activePluginCount());
        assertNull(KernelHooks.getCurrentHost());

        assertEquals(
                Arrays.asList("start:Alpha", "handoff:Alpha->Beta", "stop:Beta"),
                events
        );
        a.close();
        b.close();
    }

    @Test
    void testMultiReleasePrefixHelperAndEnvironment() {
        assertEquals("META-INF/versions/17/", ModuleLoader.extractMultiReleasePrefix("META-INF/versions/17/foo/Bar.class"));
        assertEquals("", ModuleLoader.extractMultiReleasePrefix("META-INF/versions/abc/foo/Bar.class"));
        assertEquals("", ModuleLoader.extractMultiReleasePrefix("taboolib/common/TabooLib.class"));

        assertNotEquals("skip", taboolib.boot.Environment.version());

        java.util.Properties env = new java.util.Properties();
        env.setProperty("repo-central", "https://example.invalid/central");
        env.setProperty("file-libs", "custom-libs");
        env.setProperty("taboolib-dev", "true");
        ModuleLoader.Config cfg = ModuleLoader.Config.fromProperties(env, getClass().getClassLoader());
        assertEquals("https://example.invalid/central", cfg.repoCentral);
        assertEquals("custom-libs", cfg.libraryDir.getPath());
        assertTrue(cfg.devMode);
        assertTrue(taboolib.boot.Environment.isDevMode(env));

        env.setProperty("taboolib-dev", "false");
        assertFalse(ModuleLoader.Config.fromProperties(env, getClass().getClassLoader()).devMode);
        assertFalse(taboolib.boot.Environment.isDevMode(env));
    }

    @Test
    void testContextKeyTypeSafetyIdentityIsolationNestedGetOrPutAndCloseCleanup() {
        PluginContext ctx = newContext("ScopedData");
        ContextKey<String> keyA = ContextKey.of("same.name");
        ContextKey<Integer> keyB = ContextKey.of("same.name");
        ContextKey<String> outer = ContextKey.of("outer");
        ContextKey<String> inner = ContextKey.of("inner");

        assertNull(ctx.get(keyA));
        assertNull(ctx.putIfAbsent(keyA, "hello"));
        assertEquals("hello", ctx.putIfAbsent(keyA, "ignored"));
        assertNull(ctx.put(keyB, 42));

        // 同名不同 ContextKey 实例基于对象身份隔离，绝不互相覆盖
        assertEquals("hello", ctx.get(keyA));
        assertEquals(Integer.valueOf(42), ctx.get(keyB));

        // 嵌套 getOrPut 不触发 ConcurrentHashMap Recursive update
        String computed = ctx.getOrPut(outer, () -> "wrap:" + ctx.getOrPut(inner, () -> "core"));
        assertEquals("wrap:core", computed);
        assertEquals("core", ctx.get(inner));

        assertEquals("hello", ctx.remove(keyA));
        assertNull(ctx.get(keyA));

        ctx.close();
        assertNull(ctx.get(keyB));
        assertNull(ctx.get(outer));
        assertNull(ctx.get(inner));
    }

    @Test
    void testClassValueInlineContextOfAttachLoaderAndUnloadGc() throws Exception {
        byte[] alphaBytes = generateCallerClass("com/ctxtest/AlphaCaller");
        byte[] betaBytes = generateCallerClass("com/ctxtest/BetaCaller");
        byte[] isoBytes = generateCallerClass("com/ctxtest/taboolib/IsoCaller");

        InMemoryClassLoader clB = new InMemoryClassLoader(getClass().getClassLoader(), "com.ctxtest.BetaCaller", betaBytes);
        PluginContext ctxB = new PluginContext("Beta", "1.0", tempDir.toFile(), null, clB, new Object());

        try {
            Class<?> betaCls = clB.loadClass("com.ctxtest.BetaCaller");
            assertEquals("Beta", CompletableFuture.supplyAsync(() -> invokeCaller(betaCls)).join());

            // 在独立栈帧中运行插件 A（含附属 IsolatedClassLoader）并关闭卸载，验证脱栈路由、词法优先、解绑 Fail-Fast 与 GC 回收
            WeakReference<ClassLoader>[] refs = runAlphaInIsolatedFrame(alphaBytes, isoBytes, ctxB);

            // 共享核类（AppClassLoader）不绑定单插件，正确回退到 ScopedContext
            assertEquals("Beta", ScopedContext.callWith(ctxB, () -> TabooLib.contextOf(PluginContextLifecycleTest.class).getPluginId()));

            // 卸载 A 后 B 不受影响
            assertEquals("Beta", CompletableFuture.supplyAsync(() -> invokeCaller(betaCls)).join());

            // 校验卸载的 clA 与 isoA 可完整 GC
            for (int i = 0; i < 15 && (refs[0].get() != null || refs[1].get() != null); i++) {
                System.gc();
                Thread.sleep(25);
            }
            assertNull(refs[0].get(), "Unloaded plugin ClassLoader must be GC-collected after context close");
            assertNull(refs[1].get(), "Unloaded isolated ClassLoader must be GC-collected after context close");
        } finally {
            ctxB.close();
            clB.close();
        }
    }

    @SuppressWarnings("unchecked")
    private WeakReference<ClassLoader>[] runAlphaInIsolatedFrame(byte[] alphaBytes, byte[] isoBytes, PluginContext ctxB) throws Exception {
        InMemoryClassLoader clA = new InMemoryClassLoader(getClass().getClassLoader(), "com.ctxtest.AlphaCaller", alphaBytes);
        InMemoryClassLoader isoA = new InMemoryClassLoader(getClass().getClassLoader(), "com.ctxtest.taboolib.IsoCaller", isoBytes);
        PluginContext ctxA = new PluginContext("Alpha", "1.0", tempDir.toFile(), null, clA, new Object());
        ctxA.attachClassLoader(isoA);
        try {
            final Class<?> alphaCls = clA.loadClass("com.ctxtest.AlphaCaller");
            final Class<?> isoCls = isoA.loadClass("com.ctxtest.taboolib.IsoCaller");

            // 1. 脱栈独立线程：inline 传入 MethodHandles.lookup().lookupClass() O(1) ClassValue 命中；
            //    未绑定 ScopedContext 的裸 activeContext() 不走栈遍历，直接返回 null / Fail-Fast
            assertEquals("Alpha", CompletableFuture.supplyAsync(() -> invokeCaller(alphaCls)).join());
            assertEquals("Alpha", CompletableFuture.supplyAsync(() -> invokeCaller(isoCls)).join());
            assertNull(CompletableFuture.supplyAsync(TabooLib::activeContextOrNull).join());

            // 2. 词法绑定优先于线程 ScopedContext：当 ctxB 在线程上活跃时，插件 A 代码调用 contextOf(AlphaCaller) 仍精准返回 ctxA
            assertEquals("Alpha", ScopedContext.callWith(ctxB, () -> TabooLib.contextOf(alphaCls).getPluginId()));

            // 3. 卸载 A 后立即解绑（脱栈调用 Fail-Fast 抛 MissingPluginContextException）
            ctxA.close();
            assertNull(TabooLib.contextOfOrNull(alphaCls));
            assertNull(TabooLib.contextOfOrNull(isoCls));
            assertThrows(MissingPluginContextException.class, () -> TabooLib.contextOf(alphaCls));
            return new WeakReference[]{new WeakReference<>(clA), new WeakReference<>(isoA)};
        } finally {
            ctxA.close();
            clA.close();
            isoA.close();
        }
    }

    private static String invokeCaller(Class<?> cls) {
        try {
            return (String) cls.getMethod("resolve").invoke(null);
        } catch (Throwable ex) {
            throw new RuntimeException(ex);
        }
    }

    /**
     * 生成包含 inline 快路径（MethodHandles.lookup().lookupClass() -> TabooLib.contextOf）的调用类。
     */
    private static byte[] generateCallerClass(String internalName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "resolve", "()Ljava/lang/String;", null, null);
        mv.visitCode();
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles$Lookup;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles$Lookup", "lookupClass", "()Ljava/lang/Class;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/TabooLib", "contextOf", "(Ljava/lang/Class;)Ltaboolib/common/runtime/PluginContext;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "taboolib/common/runtime/PluginContext", "getPluginId", "()Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static final class InMemoryClassLoader extends URLClassLoader {
        private final String targetName;
        private final byte[] targetBytes;

        InMemoryClassLoader(ClassLoader parent, String targetName, byte[] targetBytes) {
            super(new URL[0], parent);
            this.targetName = targetName;
            this.targetBytes = targetBytes;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (targetName.equals(name)) {
                return defineClass(name, targetBytes, 0, targetBytes.length);
            }
            return super.findClass(name);
        }
    }

    @Test
    void testKernelHookFailuresAreLoggedAndDoNotBlockOtherHandlers() {
        List<LogRecord> records = new ArrayList<>();
        Handler capture = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        Logger logger = Logger.getLogger("TabooLib");
        logger.addHandler(capture);
        List<String> events = new ArrayList<>();
        PluginContext a = newContext("Alpha");
        PluginContext b = newContext("Beta");
        try {
            KernelHooks.registerKernelHandler(new KernelHostHandler() {
                @Override public String id() { return "broken-hook"; }
                @Override public void onKernelStart(PluginContext host) { throw new IllegalStateException("start"); }
                @Override public void onHostHandoff(PluginContext oldHost, PluginContext newHost) { throw new IllegalStateException("handoff"); }
                @Override public void onKernelStop(PluginContext lastHost) { throw new IllegalStateException("stop"); }
            });
            KernelHooks.registerKernelHandler(new KernelHostHandler() {
                @Override public String id() { return "healthy-hook"; }
                @Override public void onKernelStart(PluginContext host) { events.add("start:" + host.getPluginId()); }
                @Override public void onHostHandoff(PluginContext oldHost, PluginContext newHost) {
                    events.add("handoff:" + oldHost.getPluginId() + "->" + newHost.getPluginId());
                }
                @Override public void onKernelStop(PluginContext lastHost) { events.add("stop:" + lastHost.getPluginId()); }
            });

            KernelHooks.onPluginAttach(a);
            KernelHooks.onPluginAttach(b);
            KernelHooks.onPluginDetach(a);
            KernelHooks.onPluginDetach(b);

            // 一个钩子失败不得阻断其他钩子，也不得中断插件挂载/卸载
            assertEquals(Arrays.asList("start:Alpha", "handoff:Alpha->Beta", "stop:Beta"), events);
            // 三个阶段的失败都必须带异常记录到日志，而非静默吞掉
            List<String> failed = new ArrayList<>();
            for (LogRecord r : records) {
                if (r.getLevel() == Level.WARNING && r.getMessage().contains("broken-hook") && r.getThrown() != null) {
                    failed.add(r.getThrown().getMessage());
                }
            }
            assertEquals(Arrays.asList("start", "handoff", "stop"), failed);
        } finally {
            logger.removeHandler(capture);
            a.close();
            b.close();
        }
    }

    @Test
    void testPluginContextHolderAutoBindsIsolatesAndUnbinds() throws Exception {
        byte[] holderABytes = generateContextHolderBytes("com/holder/alpha/boot/PluginContextHolder");
        byte[] holderBBytes = generateContextHolderBytes("com/holder/beta/boot/PluginContextHolder");
        InMemoryClassLoader clA = new InMemoryClassLoader(getClass().getClassLoader(), "com.holder.alpha.boot.PluginContextHolder", holderABytes);
        InMemoryClassLoader clB = new InMemoryClassLoader(getClass().getClassLoader(), "com.holder.beta.boot.PluginContextHolder", holderBBytes);
        URLClassLoader clChildWithoutOwnHolder = new URLClassLoader(new URL[0], clA);
        PluginContext ctxA = new PluginContext("Alpha", "1.0", tempDir.toFile(), null, clA, new Object()).pluginPackage("com.holder.alpha");
        PluginContext ctxB = new PluginContext("Beta", "1.0", tempDir.toFile(), null, clB, new Object()).pluginPackage("com.holder.beta");
        PluginContext ctxChild = new PluginContext("Child", "1.0", tempDir.toFile(), null, clChildWithoutOwnHolder, new Object()).pluginPackage("com.holder.alpha");
        try {
            Class<?> holderA = clA.loadClass("com.holder.alpha.boot.PluginContextHolder");
            Class<?> holderB = clB.loadClass("com.holder.beta.boot.PluginContextHolder");

            // 脱栈线程直读各自 Holder，零 ThreadLocal，且子加载器不得篡改父插件 Holder
            assertSame(ctxA, CompletableFuture.supplyAsync(() -> invokeHolder(holderA, "require")).join());
            assertSame(ctxA, CompletableFuture.supplyAsync(() -> invokeHolder(holderA, "getOrNull")).join());
            assertSame(ctxB, CompletableFuture.supplyAsync(() -> invokeHolder(holderB, "require")).join());
            assertSame(ctxB, CompletableFuture.supplyAsync(() -> invokeHolder(holderB, "getOrNull")).join());

            // 关闭 A 后立即解绑并 Fail-Fast，B 不受影响
            ctxA.close();
            assertNull(CompletableFuture.supplyAsync(() -> invokeHolder(holderA, "getOrNull")).join());
            assertThrows(MissingPluginContextException.class, () -> invokeHolderUnwrapped(holderA, "require"));
            assertSame(ctxB, CompletableFuture.supplyAsync(() -> invokeHolder(holderB, "require")).join());
        } finally {
            ctxChild.close();
            ctxA.close();
            ctxB.close();
            clChildWithoutOwnHolder.close();
            clA.close();
            clB.close();
        }
    }

    private static PluginContext invokeHolder(Class<?> holder, String method) {
        try {
            return (PluginContext) holder.getMethod(method).invoke(null);
        } catch (Throwable ex) {
            throw new RuntimeException(ex);
        }
    }

    private static PluginContext invokeHolderUnwrapped(Class<?> holder, String method) throws Throwable {
        try {
            return (PluginContext) holder.getMethod(method).invoke(null);
        } catch (java.lang.reflect.InvocationTargetException ex) {
            throw ex.getTargetException();
        }
    }

    private static byte[] generateContextHolderBytes(String internalName) {
        String ctxType = "taboolib/common/runtime/PluginContext";
        String ctxDesc = "L" + ctxType + ";";
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_VOLATILE, "context", ctxDesc, null, null).visitEnd();
        MethodVisitor bind = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "bind", "(" + ctxDesc + ")V", null, null);
        bind.visitCode();
        bind.visitVarInsn(Opcodes.ALOAD, 0);
        bind.visitFieldInsn(Opcodes.PUTSTATIC, internalName, "context", ctxDesc);
        bind.visitInsn(Opcodes.RETURN);
        bind.visitMaxs(0, 0);
        bind.visitEnd();

        MethodVisitor unbind = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "unbind", "(" + ctxDesc + ")V", null, null);
        org.objectweb.asm.Label clear = new org.objectweb.asm.Label();
        org.objectweb.asm.Label end = new org.objectweb.asm.Label();
        unbind.visitCode();
        unbind.visitVarInsn(Opcodes.ALOAD, 0);
        unbind.visitJumpInsn(Opcodes.IFNULL, clear);
        unbind.visitFieldInsn(Opcodes.GETSTATIC, internalName, "context", ctxDesc);
        unbind.visitVarInsn(Opcodes.ALOAD, 0);
        unbind.visitJumpInsn(Opcodes.IF_ACMPNE, end);
        unbind.visitLabel(clear);
        unbind.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        unbind.visitInsn(Opcodes.ACONST_NULL);
        unbind.visitFieldInsn(Opcodes.PUTSTATIC, internalName, "context", ctxDesc);
        unbind.visitLabel(end);
        unbind.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        unbind.visitInsn(Opcodes.RETURN);
        unbind.visitMaxs(0, 0);
        unbind.visitEnd();

        for (String[] pair : new String[][]{{"getOrNull", "activeContextOrNull"}, {"require", "activeContext"}}) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, pair[0], "()" + ctxDesc, null, null);
            org.objectweb.asm.Label fallback = new org.objectweb.asm.Label();
            mv.visitCode();
            mv.visitFieldInsn(Opcodes.GETSTATIC, internalName, "context", ctxDesc);
            mv.visitVarInsn(Opcodes.ASTORE, 0);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitJumpInsn(Opcodes.IFNULL, fallback);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ctxType, "isClosed", "()Z", false);
            mv.visitJumpInsn(Opcodes.IFNE, fallback);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitLabel(fallback);
            mv.visitFrame(Opcodes.F_APPEND, 1, new Object[]{ctxType}, 0, null);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/TabooLib", pair[1], "()" + ctxDesc, false);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void kernelHooksNotifiesNonHostDisablingAndDetach() {
        List<String> events = new ArrayList<>();
        String handlerId = "test-non-host-detach-" + System.nanoTime();
        KernelHostHandler handler = new KernelHostHandler() {
            @Override
            public String id() {
                return handlerId;
            }

            @Override
            public void onKernelStart(PluginContext hostContext) {
                events.add("start:" + hostContext.getPluginId());
            }

            @Override
            public void onHostHandoff(PluginContext oldHost, PluginContext newHost) {
                events.add("handoff:" + oldHost.getPluginId() + "->" + newHost.getPluginId());
            }

            @Override
            public void onKernelStop(PluginContext lastHost) {
                events.add("stop:" + lastHost.getPluginId());
            }

            @Override
            public void onPluginDisabling(PluginContext plugin) {
                events.add("disabling:" + plugin.getPluginId());
            }

            @Override
            public void onPluginDetach(PluginContext plugin) {
                events.add("detach:" + plugin.getPluginId());
            }
        };
        PluginContext hostA = new PluginContext(new Object(), "HostA", getClass().getClassLoader());
        PluginContext pluginB = new PluginContext(new Object(), "PluginB", getClass().getClassLoader());
        KernelHooks.registerKernelHandler(handler);
        try {
            KernelHooks.onPluginAttach(hostA);
            KernelHooks.onPluginAttach(pluginB);
            KernelHooks.onPluginDisabling(pluginB);
            KernelHooks.onPluginDetach(pluginB);
            KernelHooks.onPluginDisabling(hostA);
            KernelHooks.onPluginDetach(hostA);
        } finally {
            pluginB.close();
            hostA.close();
        }
        assertEquals(
                Arrays.asList("start:HostA", "disabling:PluginB", "detach:PluginB", "disabling:HostA", "stop:HostA"),
                events
        );
    }
}

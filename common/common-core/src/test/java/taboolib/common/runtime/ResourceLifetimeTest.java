package taboolib.common.runtime;

import org.junit.jupiter.api.Test;
import taboolib.common.LifeCycle;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ResourceLifetimeTest {

    private final PluginContext ctx = new PluginContext("test", "1", null, null, null, null);
    private final ContextKey<AutoCloseable> key = ContextKey.of("resource");

    /** 清理回调仍能访问插件和槽位。重入关闭不能提前清空状态或重复生成报告。 */
    @Test
    void closeReleasesStateOnlyAfterCallbacksFinish() {
        Object plugin = new Object();
        ClassLoader loader = new ClassLoader() {};
        PluginContext child = new PluginContext(plugin, "child", loader).parent(ctx);
        AutoCloseable value = () -> {};
        child.put(key, value);
        child.registerLifeCycleTask(LifeCycle.ENABLE, 0, () -> fail("Unexpected task"));
        child.registerCloseable(() -> {
            child.close();
            assertTrue(child.isClosed());
            assertSame(plugin, child.getNativePlugin());
            assertSame(loader, child.getPluginClassLoader());
            assertSame(ctx, child.getParent());
            assertSame(value, child.get(key));
        });

        child.close();
        CloseReport report = child.getCloseReport();
        child.close();

        assertSame(report, child.getCloseReport());
        assertEquals("CLOSED", report.getState());
        assertEquals(0, report.getFailed());
        assertNull(child.getNativePlugin());
        assertNull(child.getPluginClassLoader());
        assertNull(child.getParent());
        assertNull(child.get(key));
        assertTrue(child.drainLifeCycleTasks(LifeCycle.ENABLE).isEmpty());
        ctx.close();
    }

    /** 工厂执行期间已有其他值占据槽位时，仅关闭未发布的资源。 */
    @Test
    void discardOnlyUnpublishedResource() {
        AtomicInteger releases = new AtomicInteger();
        AutoCloseable existing = () -> fail("Existing value must remain open");
        AutoCloseable result = ctx.getOrCreateResource(key, () -> {
            ctx.put(key, existing);
            return releases::incrementAndGet;
        });

        assertSame(existing, result);
        assertEquals(1, releases.get());
        assertEquals(0, ctx.getCloseableCount());
        ctx.close();
        assertEquals(0, ctx.getCloseReport().getFailed());
    }

    /** 普通值、托管单例与手动注册共用一次关闭。只回收托管资源，逆序执行且不中断。 */
    @Test
    void mixedResourcesShareOneCloseOrder() {
        StringBuilder order = new StringBuilder();
        ContextKey<AutoCloseable> plain = ContextKey.of("plain");
        ctx.getOrCreateOnce(plain, () -> () -> order.append("unexpected"));
        ctx.registerCloseable(() -> order.append('a'));
        ctx.getOrCreateResource(key, () -> () -> {
            order.append('b');
            throw new IllegalStateException("injected");
        });
        ctx.registerCloseableOnce(key, () -> order.append('c'));

        assertEquals(3, ctx.getCloseableCount());
        ctx.close();
        ctx.close();

        assertEquals("cba", order.toString());
        assertEquals(1, ctx.getCloseReport().getFailed());
        assertNull(ctx.get(plain));
        assertNull(ctx.get(key));
        assertTrue(ctx.topCloseableSources(5).isEmpty());
    }

    @Test
    void closeDuringConstruction() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<AutoCloseable> factory = new CompletableFuture<>();
        AtomicInteger released = new AtomicInteger();
        CompletableFuture<?> pending = CompletableFuture.supplyAsync(() -> ctx.getOrCreateResource(key, () -> {
            entered.countDown();
            return factory.join();
        }));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        ctx.close();
        factory.complete(released::incrementAndGet);
        assertTrue(assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS)).getCause() instanceof IllegalStateException);
        assertEquals(1, released.get());
        assertEquals(1, ctx.getCloseReport().getLate());
        assertNull(ctx.get(key));
        assertThrows(IllegalStateException.class, () -> ctx.put(key, () -> {}));
        assertThrows(IllegalStateException.class, () -> ctx.putIfAbsent(key, () -> {}));
    }

    @Test
    void cacheCannotRepopulateClosedContext() {
        assertThrows(IllegalStateException.class, () -> ctx.getOrPut(key, () -> {
            ctx.close();
            return () -> {};
        }));
        assertNull(ctx.get(key));
    }

    @Test
    void concurrentInitializationAndFailureRecovery() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger released = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> ctx.getOrCreateOnce(key, () -> {
            throw new IllegalStateException("injected");
        }));
        java.util.concurrent.ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch ready = new CountDownLatch(32);
        try {
            CompletableFuture<?>[] futures = new CompletableFuture<?>[32];
            for (int i = 0; i < futures.length; i++) {
                futures[i] = CompletableFuture.supplyAsync(() -> {
                    ready.countDown();
                    try {
                        assertTrue(ready.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    return ctx.getOrCreateResource(key, () -> {
                        calls.incrementAndGet();
                        return released::incrementAndGet;
                    });
                }, pool);
            }
            CompletableFuture.allOf(futures).get(10, TimeUnit.SECONDS);
            for (CompletableFuture<?> future : futures) assertSame(ctx.get(key), future.get());
            assertEquals(1, calls.get());
            ctx.registerCloseable(() -> { throw new IllegalStateException("injected"); });
            ctx.close();
            ctx.close();
            assertEquals(1, released.get());
            assertEquals("CLOSE_FAILED", ctx.getCloseReport().getState());
            assertEquals(1, ctx.getCloseReport().getFailed());
        } finally {
            pool.shutdownNow();
        }
    }
}

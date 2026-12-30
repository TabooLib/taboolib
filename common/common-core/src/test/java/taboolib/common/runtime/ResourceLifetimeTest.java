package taboolib.common.runtime;

import org.junit.jupiter.api.Test;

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

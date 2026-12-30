package taboolib.platform

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformExecutor.PlatformRunnable
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.RuntimeDiagnostics
import taboolib.common.runtime.ScopedContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class AppRuntimeTest {

    @Test
    fun `real scheduler releases failed and cancelled callbacks and rejects late tasks`() {
        val ctx = PluginContext("test", "1", null, null, null, null)
        val session = AppRuntime().open(ctx)
        val metrics = RuntimeDiagnostics.of(ctx)
        val executor = PlatformFactory.getService<PlatformExecutor>(ctx)
        try {
            assertNull(metrics.listenerCount)
            val owner = CompletableFuture<PluginContext>()
            executor.submit(PlatformRunnable(false, true, 0, 1) {
                owner.complete(ScopedContext.currentOrNull())
                error("injected periodic failure")
            })
            assertSame(ctx, owner.get(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (metrics.taskCount != 0 && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(0, metrics.taskCount)
            val delayed = PlatformRunnable(false, true, 1200, 0) { error("unexpected callback") }
            val task = executor.submit(delayed)
            assertEquals(1, metrics.taskCount)
            task.cancel()
            task.cancel()
            assertEquals(0, metrics.taskCount)
            executor.submit(delayed)
        } finally {
            session.close()
        }
        assertEquals(0, metrics.taskCount)
        assertEquals("CLOSED", ctx.closeReport.state)
        executor.submit(PlatformRunnable(true, false, 0, 0) { error("late callback") })
        assertEquals(0, metrics.taskCount)
    }
}

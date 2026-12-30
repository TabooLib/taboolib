package taboolib.common.platform.service

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import taboolib.common.runtime.PluginContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class PlatformLifecycleTest {

    private val ctx = PluginContext("test", "1", null, null, null, null)

    @Test
    fun `startup rejection drains pending and scheduled tasks even when cleanup throws`() {
        val started = mutableListOf<Int>()
        val cancelled = mutableListOf<Int>()
        val queue = PlatformTaskQueue<Int>(ctx, {
            started.add(it)
            if (it == 2) error("rejected")
        }, {
            cancelled.add(it)
            if (it == 1) error("cleanup")
        })
        (1..3).forEach(queue::submit)
        val failure = assertThrows(IllegalStateException::class.java) { queue.start() }
        assertEquals("rejected", failure.message)
        assertEquals("cleanup", failure.suppressed.single().message)
        assertEquals(listOf(1, 2), started)
        assertEquals(listOf(1, 2, 3), cancelled.sorted())
        assertEquals(0, queue.size)
        queue.close()
        queue.submit(4)
        assertEquals(4, cancelled.last())
        assertEquals(0, queue.size)
    }

    @Test
    fun `direct scheduling before platform startup is tracked but never replayed`() {
        val started = mutableListOf<Int>()
        val cancelled = mutableListOf<Int>()
        val queue = PlatformTaskQueue<Int>(ctx, { started.add(it) }, { cancelled.add(it) })
        queue.schedule(1) { started.add(1) }
        queue.submit(2)
        assertThrows(IllegalStateException::class.java) { queue.schedule(3) { error("rejected") } }
        assertEquals(2, queue.size)
        assertTrue(queue.start())
        assertFalse(queue.start())
        assertEquals(listOf(1, 2), started)
        queue.close()
        assertEquals(listOf(3, 1, 2), cancelled)
    }

    @Test
    fun `listener registration racing close rolls back only once`() {
        val entered = CompletableFuture<Unit>()
        val resume = CompletableFuture<Unit>()
        val removed = mutableListOf<String>()
        val registry = PlatformListenerRegistry<String>(ctx) { removed.add(it) }
        val pending = CompletableFuture.runAsync {
            registry.register("delayed") {
                entered.complete(Unit)
                resume.get(5, TimeUnit.SECONDS)
            }
        }
        entered.get(5, TimeUnit.SECONDS)
        registry.close()
        resume.complete(Unit)
        pending.get(5, TimeUnit.SECONDS)
        registry.unregister("delayed")
        assertEquals(listOf("delayed"), removed)
        assertEquals(0, registry.size)
    }

    @Test
    fun `listener failures keep rollback cause and do not skip remaining cleanup`() {
        val attempts = mutableListOf<String>()
        val registry = PlatformListenerRegistry<String>(ctx) {
            attempts.add(it)
            if (it != "ok") error("unregister $it")
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            registry.register("partial") { error("injected") }
        }
        assertEquals("unregister partial", failure.suppressed.single().message)
        registry.register("bad") {}
        registry.register("ok") {}
        assertThrows(IllegalStateException::class.java) { registry.unregister("bad") }
        assertEquals(2, registry.size)
        assertThrows(IllegalStateException::class.java) { registry.close() }
        assertEquals(listOf("partial", "bad", "ok", "bad"), attempts)
    }

    @Test
    fun `native handle returned after self cancellation is cancelled once`() {
        var releases = 0
        var cancellations = 0
        val task = object : PlatformScheduledTask<Int>(ctx, PlatformExecutor.PlatformRunnable(false, true, 0, 1) { cancel() }) {
            fun publish() = attach(42)
            override fun cancelNative(handle: Int) { cancellations++ }
            override fun release() { releases++ }
        }
        task.run()
        task.publish()
        task.cancel()
        task.run()
        assertEquals(1, releases)
        assertEquals(1, cancellations)
    }
}

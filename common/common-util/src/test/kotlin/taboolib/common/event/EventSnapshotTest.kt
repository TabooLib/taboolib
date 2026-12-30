package taboolib.common.event

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import taboolib.common.event.InternalEventBus.FailurePolicy
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext

class EventSnapshotTest {

    private class Hit : CancelableInternalEvent()

    private val host = PluginContext("host", "1", null, null, null, null)

    @Test
    fun `owner is independent of caller and policy preserves cancellation`() {
        val child = PluginContext("child", "1", null, null, null, null)
        val order = mutableListOf<Int>()
        ScopedContext.runWith(child) {
            InternalEventBus.listen(host, Hit::class.java, 1) {
                assertSame(host, ScopedContext.currentOrNull())
                order.add(1)
            }
            assertSame(child, ScopedContext.currentOrNull())
        }
        child.close()
        InternalEventBus.listen(host, Hit::class.java, 0, failurePolicy = FailurePolicy.CONTINUE) { error("injected") }
        InternalEventBus.listen(host, Hit::class.java, 1) { order.add(2) }
        InternalEventBus.listen(host, Hit::class.java, 2, failurePolicy = FailurePolicy.CANCEL_AND_STOP) { error("injected") }
        InternalEventBus.listen(host, Hit::class.java, 3) { order.add(3) }
        assertFalse(Hit().callIf())
        assertEquals(listOf(1, 2), order)
        assertNull(ScopedContext.currentOrNull())
        assertEquals(5, InternalEventBus.listenerCount(host))
        host.close()
        assertFalse(InternalEventBus.isListening(Hit::class.java))
    }

    @Test
    fun `changes during dispatch apply on next call and default remains fail fast`() {
        var hits = 0
        val last = InternalEventBus.listen(host, Hit::class.java, 2) { hits++ }
        InternalEventBus.listen(host, Hit::class.java, 0) { last.cancel() }
        InternalEventBus.listen(host, Hit::class.java, 1, true) { hits += 10 }
        Hit().apply { isCancelled = true }.call()
        assertEquals(1, hits)
        Hit().call()
        assertEquals(11, hits)
        InternalEventBus.listen(host, Hit::class.java, -1) { error("stop") }
        assertThrows(IllegalStateException::class.java) { Hit().call() }
        assertEquals(11, hits)
        host.close()
    }
}

package taboolib.module.incision.gate

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import taboolib.boot.ClassLoaderBridge
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Gate 通过 6.5 共享根发布：不依赖 Instrumentation，且并发发布只有一个实例生效。 */
@DisplayName("Gate 共享槽位")
class SharedGateSlotTest {

    private val api = 97

    @AfterEach
    fun cleanup() {
        ClassLoaderBridge.sharedMap("incision.gate").remove("v$api")
    }

    @Test
    fun `publish is visible through shared root and arbitrates races`() {
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val winners = (0 until threads).map {
            pool.submit<Any> {
                start.await()
                SharedGateSlot.publishIfAbsent(api, DefaultIncisionGate(api))
            }
        }
        start.countDown()
        val results = winners.map { it.get(5, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(1, results.toSet().size, "并发发布只能有一个 gate 生效")
        assertSame(results.first(), SharedGateSlot.get(api))
        // 共享根是引导类型容器，其他插件 ClassLoader 直接可见
        assertSame(results.first(), ClassLoaderBridge.sharedMap("incision.gate")["v$api"])
    }

    @Test
    fun `gate registration survives loader boundaries`() = GateSmoke.verify()

    @Test
    fun `joining an existing slot records the binding for release`() {
        val existing = DefaultIncisionGate(api)
        SharedGateSlot.publishIfAbsent(api, existing)
        try {
            assertSame(existing, IncisionGateLocator.locateOrCreate(api))
            assertSame(existing, GateBootstrapper.current())
        } finally {
            GateBootstrapper.release(javaClass.classLoader)
        }
        assertNull(GateBootstrapper.current())
    }

    @Test
    fun `clear only removes own instance`() {
        val mine = DefaultIncisionGate(api)
        val other = DefaultIncisionGate(api)
        SharedGateSlot.publishIfAbsent(api, mine)
        SharedGateSlot.clear(api, other)
        assertSame(mine, SharedGateSlot.get(api), "不得清除其他插件发布的 gate")
        SharedGateSlot.clear(api, mine)
        assertNull(SharedGateSlot.get(api))
    }
}

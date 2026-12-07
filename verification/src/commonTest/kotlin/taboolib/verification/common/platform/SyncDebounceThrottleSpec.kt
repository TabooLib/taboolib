package taboolib.verification.common.platform

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import taboolib.common.function.DebounceFunction
import taboolib.common.function.ThrottleFunction
import taboolib.common.function.debounce
import taboolib.common.function.throttle
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformIO
import taboolib.common.util.runSync
import taboolib.common.util.sync
import taboolib.verification.common.CommonSandbox
import taboolib.verification.common.WithCommonSandbox
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 覆盖 SyncExecutor、DebounceFunction、ThrottleFunction 的高风险并发与生命周期边界：
 * - sync/runSync 异常透传（回归：此前抛异常会导致异步调用线程永久死锁）；
 * - DebounceFunction.Singleton clearAll/removeKey 真正取消任务；
 * - Debounce/Throttle 全局类型在插件关闭时自动摘除，防 ClassLoader 泄漏；
 * - ThrottleFunction.Singleton clearAll 真正重置冷却 + 并发原子性。
 */
@WithCommonSandbox
class SyncDebounceThrottleSpec {

    private class TestExecutorService(private val pluginIdName: String, private val dataDir: File) : PlatformExecutor, PlatformIO, AutoCloseable {
        val mainThreadId = AtomicReference<Long>(0L)
        val mainLoop: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "test-primary-thread").also { mainThreadId.set(it.id) }
        }
        val asyncPool: ScheduledExecutorService = Executors.newScheduledThreadPool(2)

        override val pluginId: String get() = pluginIdName
        override val pluginVersion: String get() = "1.0.0"
        override val isPrimaryThread: Boolean
            get() = Thread.currentThread().id == mainThreadId.get()

        @Suppress("UNCHECKED_CAST")
        override fun <T> server(): T = Any() as T
        override fun info(vararg message: Any?) {}
        override fun severe(vararg message: Any?) {}
        override fun warning(vararg message: Any?) {}
        override fun releaseResourceFile(source: String, target: String, replace: Boolean): File = File(dataDir, target)
        override fun getJarFile(): File = File(dataDir, "$pluginIdName.jar")
        override fun getDataFolder(): File = dataDir
        override fun getPlatformData(): Map<String, Any> = emptyMap()

        override fun start() {}

        override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
            val cancelled = AtomicBoolean(false)
            val futureRef = AtomicReference<java.util.concurrent.ScheduledFuture<*>>()
            val handle = object : PlatformExecutor.PlatformTask {
                override fun cancel() {
                    cancelled.set(true)
                    futureRef.get()?.cancel(false)
                }
            }
            val targetPool = if (runnable.async) asyncPool else mainLoop
            val delayMs = (runnable.delay * 50L).coerceAtLeast(0L)
            val future = targetPool.schedule({
                if (!cancelled.get()) {
                    runnable.executor(handle)
                }
            }, delayMs, TimeUnit.MILLISECONDS)
            futureRef.set(future)
            if (cancelled.get()) {
                future.cancel(false)
            }
            return handle
        }

        override fun close() {
            mainLoop.shutdownNow()
            asyncPool.shutdownNow()
        }
    }

    @Test
    fun `sync and runSync return values and propagate exceptions without deadlocking`(sandbox: CommonSandbox) {
        val plugin = sandbox.createPlugin("SyncPlugin")
        TestExecutorService("SyncPlugin", sandbox.workDir).use { exec ->
            // 触发主线程创建，记录主线程 ID
            exec.mainLoop.submit {}.get(2, TimeUnit.SECONDS)
            PlatformFactory.registerService(PlatformExecutor::class.java.name, exec, plugin.ctx)
            PlatformFactory.registerService(PlatformIO::class.java.name, exec, plugin.ctx)

            // 1. 异步线程调用 sync 成功切回主线程并返回结果
            val value = plugin.scoped {
                sync {
                    assertTrue(exec.isPrimaryThread, "sync block must run on primary thread")
                    "from-main"
                }
            }
            assertEquals("from-main", value)

            // 2. 异步线程调用 sync/runSync 且回调抛异常时必须立即透传原异常（绝不可死锁）
            val syncErr = assertThrows(IllegalArgumentException::class.java) {
                plugin.scoped { sync<String> { throw IllegalArgumentException("boom-sync") } }
            }
            assertEquals("boom-sync", syncErr.message)

            val runSyncErr = assertThrows(IllegalStateException::class.java) {
                plugin.scoped { runSync<String> { throw IllegalStateException("boom-runSync") } }
            }
            assertEquals("boom-runSync", runSyncErr.message)

            // 3. 主线程调用 sync 拒绝，runSync 直接内联执行
            val onMainResult = exec.mainLoop.submit<String> {
                plugin.scoped {
                    assertThrows(IllegalStateException::class.java) { sync { "never" } }
                    runSync { "inline-main" }
                }
            }.get(2, TimeUnit.SECONDS)
            assertEquals("inline-main", onMainResult)
        }
    }

    @Test
    fun `DebounceFunction cancels Singleton on clearAll, collapses bursts, and unregisters on context close`(sandbox: CommonSandbox) {
        class GlobalMarkerKey(val name: String)
        DebounceFunction.registerGlobalType(GlobalMarkerKey::class.java)

        val plugin = sandbox.createPlugin("DebouncePlugin")
        TestExecutorService("DebouncePlugin", sandbox.workDir).use { exec ->
            exec.mainLoop.submit {}.get(2, TimeUnit.SECONDS)
            PlatformFactory.registerService(PlatformExecutor::class.java.name, exec, plugin.ctx)
            PlatformFactory.registerService(PlatformIO::class.java.name, exec, plugin.ctx)

            // 1. Singleton.clearAll() 必须真正取消挂起任务
            val cancelledHits = AtomicInteger(0)
            val singleton = plugin.scoped { debounce(delay = 150L, async = true) { cancelledHits.incrementAndGet() } }
            plugin.scoped {
                singleton()
                singleton.clearAll()
            }
            Thread.sleep(260)
            assertEquals(0, cancelledHits.get(), "Singleton.clearAll() must cancel pending debounced task")

            // 2. Parameterized 突发调用合并为最后一次参数且只触发一次
            val captured = CopyOnWriteArrayList<String>()
            val latch = CountDownLatch(1)
            val paramDebounce = plugin.scoped {
                debounce<GlobalMarkerKey, String>(delay = 100L, async = true) { k, v ->
                    captured += "${k.name}:$v"
                    latch.countDown()
                }
            }
            assertTrue(paramDebounce in DebounceFunction.allDebounceFunctions)
            val key = GlobalMarkerKey("alice")
            plugin.scoped {
                paramDebounce(key, "v1")
                paramDebounce(key, "v2")
                paramDebounce(key, "v3")
            }
            assertTrue(latch.await(2, TimeUnit.SECONDS), "Debounced task must fire")
            Thread.sleep(150)
            assertEquals(listOf("alice:v3"), captured)

            // 3. 插件关闭时必须从全局表自动摘除，防止 ClassLoader 泄漏
            plugin.ctx.close()
            assertFalse(
                paramDebounce in DebounceFunction.allDebounceFunctions,
                "Closing PluginContext must evict DebounceFunction from global registry",
            )
        }
    }

    @Test
    fun `ThrottleFunction resets Singleton on clearAll, enforces concurrency atomicity, and unregisters on close`(sandbox: CommonSandbox) {
        class GlobalThrottleKey(val id: Int)
        ThrottleFunction.registerGlobalType(GlobalThrottleKey::class.java)

        val plugin = sandbox.createPlugin("ThrottlePlugin")

        // 1. Singleton.clearAll() 与 removeKey(Unit) 必须真正重置冷却
        val singletonHits = AtomicInteger(0)
        val single = throttle(delay = 60_000L) { singletonHits.incrementAndGet() }
        single()
        single()
        assertEquals(1, singletonHits.get())
        single.clearAll()
        single()
        assertEquals(2, singletonHits.get(), "Singleton.clearAll() must reset cooldown")

        // 2. 8 线程并发竞争同一 key 的窗口期内必须严格仅放行 1 次
        val concurrentHits = AtomicInteger(0)
        val keyed = plugin.scoped {
            throttle<GlobalThrottleKey>(delay = 60_000L) { concurrentHits.incrementAndGet() }
        }
        assertTrue(keyed in ThrottleFunction.allThrottleFunctions)
        val sharedKey = GlobalThrottleKey(1)
        val pool = Executors.newFixedThreadPool(8)
        val gate = CountDownLatch(1)
        val done = CountDownLatch(8)
        try {
            repeat(8) {
                pool.submit {
                    gate.await()
                    keyed(sharedKey)
                    done.countDown()
                }
            }
            gate.countDown()
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals(1, concurrentHits.get(), "Concurrent throttle calls within window must execute exactly once")
        } finally {
            pool.shutdownNow()
        }

        // 3. 插件关闭后从全局表摘除
        plugin.ctx.close()
        assertFalse(
            keyed in ThrottleFunction.allThrottleFunctions,
            "Closing PluginContext must evict ThrottleFunction from global registry",
        )
    }
}

package taboolib.module.incision.runtime

import io.izzel.incision.bridge.IncisionBridge
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.gate.AdviceProxy
import taboolib.module.incision.gate.DefaultIncisionGate
import taboolib.module.incision.lifecycle.AutoHealHandler
import taboolib.module.incision.weaver.BridgeClassLoader
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@DisplayName("6.5 高并发注册、注销与分发压测")
class IncisionConcurrencyStressTest {

    private val hotTarget = MethodCoordinate("com/example/StressTarget", "tick", "(I)I")
    private val aliasTarget = MethodCoordinate("com/example/StressRuntime", "tickMapped", "(I)I")

    @BeforeEach
    fun setUp() {
        CanonicalBridge.bind(IncisionBridge::class.java)
        IncisionBridge.registerLocalDispatcher(TheatreDispatcher::class.java)
        TheatreDispatcher.clear()
        SurgeryRegistry.clear()
        BridgeClassLoader.INSTANCE.clear()
    }

    @AfterEach
    fun tearDown() {
        SurgeryRegistry.list().toList().forEach { it.heal() }
        TheatreDispatcher.clear()
        SurgeryRegistry.clear()
        BridgeClassLoader.INSTANCE.clear()
        IncisionBridge.unregisterLocalDispatcher(TheatreDispatcher::class.java.classLoader)
    }

    @Test
    @DisplayName("多线程高频并发 dispatch + register/unregister/AutoHeal：0 异常、0 CME、0 死锁、常驻锚点永不丢失")
    fun concurrentTheatreDispatcherRegisterUnregisterAndDispatch() {
        val anchorLoader = object : ClassLoader(javaClass.classLoader) {}
        val anchorHits = AtomicInteger()
        val anchorEntry = AdviceEntry(
            id = "stress-anchor",
            kind = AdviceKind.SPLICE,
            target = hotTarget,
            priority = 1000,
            handler = { theatre ->
                anchorHits.incrementAndGet()
                val n = theatre.arg<Int>(0) ?: 0
                val downstream = theatre.resume.proceed(n) as? Int ?: n
                downstream + 1
            },
            pluginName = "anchor",
            classLoader = WeakReference(anchorLoader),
        )
        TheatreDispatcher.register(anchorEntry)

        val dispatcherThreads = 4
        val mutatorThreads = 4
        val iterations = 1500
        val pool = Executors.newFixedThreadPool(dispatcherThreads + mutatorThreads)
        val startGate = CountDownLatch(1)
        val mutatorsDone = CountDownLatch(mutatorThreads)
        val allDone = CountDownLatch(dispatcherThreads + mutatorThreads)
        val stopDispatchers = AtomicBoolean(false)
        val totalDispatches = AtomicInteger()
        val firstFailure = AtomicReference<Throwable?>()

        try {
            // 4 个分发线程持续通过 TheatreDispatcher 与 IncisionBridge 高频分发
            repeat(dispatcherThreads) { workerId ->
                pool.submit {
                    try {
                        startGate.await()
                        var seq = 0
                        while (!stopDispatchers.get() || seq < 200) {
                            val input = seq++
                            val spliceRes = TheatreDispatcher.dispatch(
                                "${hotTarget.signature}@SPLICE",
                                null,
                                arrayOf(input),
                            ) { args -> args[0] } as Int
                            if (spliceRes != input + 1) {
                                throw AssertionError("锚点切面返回值异常: worker=$workerId expected=${input + 1} actual=$spliceRes")
                            }
                            TheatreDispatcher.dispatch("${hotTarget.signature}@LEAD", null, arrayOf(input))
                            IncisionBridge.dispatch(
                                IncisionConcurrencyStressTest::class.java,
                                "${hotTarget.signature}@LEAD",
                                null,
                                arrayOf(input),
                            )
                            totalDispatches.incrementAndGet()
                        }
                    } catch (t: Throwable) {
                        firstFailure.compareAndSet(null, t)
                    } finally {
                        allDone.countDown()
                    }
                }
            }

            // 4 个变更线程高频循环注册/覆盖/注销动态插件切面（含普通、通配、运行时别名与 AutoHeal）
            repeat(mutatorThreads) { mutatorId ->
                pool.submit {
                    try {
                        startGate.await()
                        val dynamicLoader = object : ClassLoader(javaClass.classLoader) {}
                        val wildcardTarget = MethodCoordinate(hotTarget.owner, hotTarget.name, "(*)")
                        repeat(iterations) { i ->
                            val leadId = "dyn-$mutatorId-lead-${i % 16}"
                            val leadEntry = AdviceEntry(
                                id = leadId,
                                kind = AdviceKind.LEAD,
                                target = hotTarget,
                                priority = i % 50,
                                handler = { null },
                                pluginName = "dyn-$mutatorId",
                                classLoader = WeakReference(dynamicLoader),
                            )
                            TheatreDispatcher.register(leadEntry)
                            TheatreDispatcher.registerRuntimeAlias(aliasTarget, listOf(leadEntry))

                            if (i % 7 == 0) {
                                val wild = AdviceEntry(
                                    id = "dyn-$mutatorId-wild",
                                    kind = AdviceKind.LEAD,
                                    target = wildcardTarget,
                                    priority = 5,
                                    handler = { null },
                                    pluginName = "dyn-$mutatorId",
                                    classLoader = WeakReference(dynamicLoader),
                                )
                                TheatreDispatcher.register(wild)
                                TheatreDispatcher.unregister(wildcardTarget, wild.id)
                            }

                            if (i % 13 == 0) {
                                AutoHealHandler.healByClassLoader(dynamicLoader)
                            } else {
                                TheatreDispatcher.unregister(hotTarget, leadId)
                            }
                        }
                        AutoHealHandler.healByClassLoader(dynamicLoader)
                    } catch (t: Throwable) {
                        firstFailure.compareAndSet(null, t)
                    } finally {
                        mutatorsDone.countDown()
                        allDone.countDown()
                    }
                }
            }

            startGate.countDown()
            assertTrue(mutatorsDone.await(20, TimeUnit.SECONDS), "并发 mutator 线程疑似死锁或超时")
            stopDispatchers.set(true)
            assertTrue(allDone.await(20, TimeUnit.SECONDS), "并发 dispatcher 线程疑似死锁或超时")
            firstFailure.get()?.let { throw it }

            assertTrue(totalDispatches.get() >= dispatcherThreads * 200)
            assertEquals(totalDispatches.get(), anchorHits.get(), "常驻锚点在并发变更期间不得出现任何一次丢触发或重复触发")

            // 全部动态插件卸载后，链上应仅剩唯一常驻锚点且无重复条目
            val remaining = TheatreDispatcher.findChain(hotTarget)?.list().orEmpty()
            assertEquals(listOf("stress-anchor"), remaining.map { it.id })
            assertNull(TheatreDispatcher.findChain(aliasTarget))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @DisplayName("DefaultIncisionGate 高并发 register/unregister/heal/dispatch：0 异常、0 丢链、优先级恒定有序")
    fun concurrentDefaultIncisionGateRegisterUnregisterAndDispatch() {
        val gate = DefaultIncisionGate(apiVersion = 2)
        val anchorLoader = object : ClassLoader(javaClass.classLoader) {}
        val sig = hotTarget.signature
        val anchorFired = AtomicInteger()

        gate.register(
            sig,
            object : AdviceProxy {
                override val incisionId: String = "gate-anchor"
                override val kind: String = "SPLICE"
                override val priority: Int = 1000
                override val pluginName: String = "anchor"
                override fun classLoader(): ClassLoader = anchorLoader
                override fun invoke(targetSignature: String, self: Any?, args: Array<Any?>): Any? {
                    anchorFired.incrementAndGet()
                    return "anchor-ok"
                }
            },
        )

        val readers = 4
        val writers = 4
        val iterations = 1500
        val pool = Executors.newFixedThreadPool(readers + writers)
        val startGate = CountDownLatch(1)
        val writersDone = CountDownLatch(writers)
        val allDone = CountDownLatch(readers + writers)
        val stopReaders = AtomicBoolean(false)
        val dispatches = AtomicInteger()
        val firstFailure = AtomicReference<Throwable?>()

        try {
            repeat(readers) {
                pool.submit {
                    try {
                        startGate.await()
                        var count = 0
                        while (!stopReaders.get() || count < 200) {
                            val result = gate.dispatch(sig, null, emptyArray())
                            if (result != "anchor-ok") {
                                throw AssertionError("并发更新期间 Gate 丢失了常驻锚点结果: actual=$result")
                            }
                            dispatches.incrementAndGet()
                            count++
                        }
                    } catch (t: Throwable) {
                        firstFailure.compareAndSet(null, t)
                    } finally {
                        allDone.countDown()
                    }
                }
            }

            repeat(writers) { writerId ->
                pool.submit {
                    try {
                        startGate.await()
                        val cl = object : ClassLoader(javaClass.classLoader) {}
                        repeat(iterations) { i ->
                            val token = gate.register(
                                sig,
                                object : AdviceProxy {
                                    override val incisionId: String = "gate-dyn-$writerId-${i % 8}"
                                    override val kind: String = "LEAD"
                                    override val priority: Int = i % 100
                                    override val pluginName: String = "dyn-$writerId"
                                    override fun classLoader(): ClassLoader = cl
                                    override fun invoke(targetSignature: String, self: Any?, args: Array<Any?>): Any? = null
                                },
                            )
                            if (i % 11 == 0) {
                                gate.healByClassLoader(cl)
                            } else {
                                gate.unregister(token)
                            }
                        }
                        gate.healByClassLoader(cl)
                    } catch (t: Throwable) {
                        firstFailure.compareAndSet(null, t)
                    } finally {
                        writersDone.countDown()
                        allDone.countDown()
                    }
                }
            }

            startGate.countDown()
            assertTrue(writersDone.await(20, TimeUnit.SECONDS), "Gate 并发写入线程超时")
            stopReaders.set(true)
            assertTrue(allDone.await(20, TimeUnit.SECONDS), "Gate 并发读取线程超时")
            firstFailure.get()?.let { throw it }

            assertEquals(dispatches.get(), anchorFired.get(), "常驻锚点在每次 Gate 分发中都必须精确触发一次")
            assertEquals(listOf("gate-anchor"), gate.listByPlugin("anchor"))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @DisplayName("IncisionBridge.targetRoutes 高并发注册与注销路由不丢常驻路由且不产生重复路由")
    fun concurrentIncisionBridgeTargetRouteChurn() {
        val targetSig = "com/example/BridgeStress.ping()V"
        val anchorHits = AtomicInteger()
        AnchorBridgeDispatcher.counter = anchorHits
        IncisionBridge.registerLocalTarget(AnchorBridgeDispatcher::class.java, targetSig)

        val readers = 3
        val writers = 3
        val iterations = 1500
        val pool = Executors.newFixedThreadPool(readers + writers)
        val startGate = CountDownLatch(1)
        val writersDone = CountDownLatch(writers)
        val allDone = CountDownLatch(readers + writers)
        val stopReaders = AtomicBoolean(false)
        val dispatches = AtomicInteger()
        val firstFailure = AtomicReference<Throwable?>()

        try {
            repeat(readers) {
                pool.submit {
                    try {
                        startGate.await()
                        var count = 0
                        while (!stopReaders.get() || count < 200) {
                            val res = IncisionBridge.dispatch(
                                IncisionConcurrencyStressTest::class.java,
                                "$targetSig@LEAD",
                                null,
                                emptyArray(),
                            )
                            if (res != "anchor") {
                                throw AssertionError("并发变更期间 Bridge 常驻目标路由丢失: actual=$res")
                            }
                            dispatches.incrementAndGet()
                            count++
                        }
                    } catch (t: Throwable) {
                        firstFailure.compareAndSet(null, t)
                    } finally {
                        allDone.countDown()
                    }
                }
            }

            repeat(writers) { writerId ->
                pool.submit {
                    try {
                        startGate.await()
                        val bytes = TransientBridgeDispatcher::class.java.getResourceAsStream(
                            "/${TransientBridgeDispatcher::class.java.name.replace('.', '/')}.class"
                        )!!.use { it.readBytes() }
                        val isolatedCl = object : ClassLoader(javaClass.classLoader) {
                            fun defineDispatcher(): Class<*> =
                                defineClass(TransientBridgeDispatcher::class.java.name, bytes, 0, bytes.size)
                        }
                        val isolatedDispatcher = isolatedCl.defineDispatcher()
                        repeat(iterations) {
                            IncisionBridge.registerLocalTarget(isolatedDispatcher, targetSig)
                            // 同时穿插重复注册常驻锚点，检验去重与并发注销互不误伤
                            if (writerId == 0) {
                                IncisionBridge.registerLocalTarget(AnchorBridgeDispatcher::class.java, targetSig)
                            }
                            IncisionBridge.unregisterLocalTarget(isolatedCl, targetSig)
                        }
                    } catch (t: Throwable) {
                        firstFailure.compareAndSet(null, t)
                    } finally {
                        writersDone.countDown()
                        allDone.countDown()
                    }
                }
            }

            startGate.countDown()
            assertTrue(writersDone.await(20, TimeUnit.SECONDS), "Bridge 并发写入线程超时")
            stopReaders.set(true)
            assertTrue(allDone.await(20, TimeUnit.SECONDS), "Bridge 并发读取线程超时")
            firstFailure.get()?.let { throw it }

            assertEquals(dispatches.get(), anchorHits.get(), "重复注册同一 dispatcher 不得导致同一目标被多次调用")
        } finally {
            pool.shutdownNow()
            AnchorBridgeDispatcher.counter = null
            IncisionBridge.unregisterLocalTarget(AnchorBridgeDispatcher::class.java.classLoader, targetSig)
            IncisionBridge.unregisterLocalTarget(TransientBridgeDispatcher::class.java.classLoader, targetSig)
        }
    }

    object AnchorBridgeDispatcher {
        @Volatile
        var counter: AtomicInteger? = null

        @JvmStatic
        fun dispatch(
            @Suppress("UNUSED_PARAMETER") targetSig: String,
            @Suppress("UNUSED_PARAMETER") self: Any?,
            @Suppress("UNUSED_PARAMETER") args: Array<Any?>,
        ): Any {
            counter?.incrementAndGet()
            return "anchor"
        }
    }

    object TransientBridgeDispatcher {
        @JvmStatic
        fun dispatch(
            @Suppress("UNUSED_PARAMETER") targetSig: String,
            @Suppress("UNUSED_PARAMETER") self: Any?,
            @Suppress("UNUSED_PARAMETER") args: Array<Any?>,
        ): Any? = null
    }
}

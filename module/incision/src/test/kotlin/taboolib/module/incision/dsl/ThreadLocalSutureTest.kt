package example.incision.dsl

import io.izzel.incision.bridge.IncisionBridge
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import taboolib.module.incision.annotation.SurgeryDesk
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.dsl.Scalpel
import taboolib.module.incision.dsl.ScalpelBuilder
import taboolib.module.incision.dsl.ThreadLocalSuture
import taboolib.module.incision.runtime.CanonicalBridge
import taboolib.module.incision.runtime.SurgeryRegistry
import taboolib.module.incision.runtime.TheatreDispatcher
import taboolib.module.incision.weaver.BridgeClassLoader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@DisplayName("ThreadLocalSuture 嵌套重入、异常恢复与多线程隔离")
class ThreadLocalSutureTest {

    private val target = MethodCoordinate("com/example/TlsTarget", "work", "(Ljava/lang/String;)Ljava/lang/String;")
    private val descriptor = "com.example.TlsTarget#work(java.lang.String)java.lang.String"

    @BeforeEach
    fun setUp() {
        CanonicalBridge.bind(IncisionBridge::class.java)
        IncisionBridge.registerLocalDispatcher(TheatreDispatcher::class.java)
        TheatreDispatcher.clear()
        SurgeryRegistry.clear()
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
    @DisplayName("多层嵌套激活维持深度计数，内层退出不会提前关闭外层作用域，且多余退栈不下溢")
    fun nestedReentrantActivationMaintainsDepthAndCleansUp() {
        val hits = AtomicInteger()
        val tls = TestTlsDesk.create {
            lead(descriptor) { hits.incrementAndGet() }
        }

        try {
            assertFalse(tls.isActiveOnCurrentThread())
            assertEquals(0, tls.activationDepthOnCurrentThread())
            TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("idle"))
            assertEquals(0, hits.get())

            // 3 层嵌套激活
            tls.activateOnCurrentThread()
            assertEquals(1, tls.activationDepthOnCurrentThread())
            TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("L1"))
            assertEquals(1, hits.get())

            tls.activateOnCurrentThread()
            assertEquals(2, tls.activationDepthOnCurrentThread())
            tls.activateOnCurrentThread()
            assertEquals(3, tls.activationDepthOnCurrentThread())

            // 退出第 3 层，第 1/2 层仍必须保持激活
            tls.deactivateOnCurrentThread()
            assertEquals(2, tls.activationDepthOnCurrentThread())
            assertTrue(tls.isActiveOnCurrentThread())
            TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("L2"))
            assertEquals(2, hits.get())

            // 退出第 2 层，第 1 层仍激活
            tls.deactivateOnCurrentThread()
            assertEquals(1, tls.activationDepthOnCurrentThread())
            assertTrue(tls.isActiveOnCurrentThread())
            TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("L1-again"))
            assertEquals(3, hits.get())

            // 退出第 1 层后彻底失活并移除 ThreadLocal 槽位
            tls.deactivateOnCurrentThread()
            assertFalse(tls.isActiveOnCurrentThread())
            assertEquals(0, tls.activationDepthOnCurrentThread())
            assertNull(readRawThreadLocalDepth(tls), "完全退出后不得残留脏 ThreadLocal")
            TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("after-exit"))
            assertEquals(3, hits.get())

            // 额外重复 deactivate 不得产生负数深度，也不得写入 ThreadLocal
            tls.deactivateOnCurrentThread()
            assertEquals(0, tls.activationDepthOnCurrentThread())
            assertNull(readRawThreadLocalDepth(tls))

            // 再次激活仍从深度 1 起算
            tls.activateOnCurrentThread()
            assertEquals(1, tls.activationDepthOnCurrentThread())
            tls.deactivateOnCurrentThread()
            assertNull(readRawThreadLocalDepth(tls))
        } finally {
            tls.close()
        }
    }

    @Test
    @DisplayName("嵌套块抛出异常后准确回退深度并清除脏 ThreadLocal")
    fun exceptionRecoveryRestoresDepthAndRemovesThreadLocal() {
        val hits = AtomicInteger()
        val tls = TestTlsDesk.create {
            lead(descriptor) { hits.incrementAndGet() }
        }

        try {
            val outerError = assertThrows(IllegalStateException::class.java) {
                tls.runActive {
                    assertEquals(1, tls.activationDepthOnCurrentThread())
                    // 内层抛异常并被外层捕获：外层仍应处于深度 1
                    assertThrows(IllegalArgumentException::class.java) {
                        tls.runActive {
                            assertEquals(2, tls.activationDepthOnCurrentThread())
                            TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("inner"))
                            throw IllegalArgumentException("inner-boom")
                        }
                    }
                    assertEquals(1, tls.activationDepthOnCurrentThread())
                    assertTrue(tls.isActiveOnCurrentThread())
                    TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("outer-after-inner-catch"))
                    throw IllegalStateException("outer-boom")
                }
            }
            assertEquals("outer-boom", outerError.message)
            assertEquals(2, hits.get())
            assertFalse(tls.isActiveOnCurrentThread())
            assertEquals(0, tls.activationDepthOnCurrentThread())
            assertNull(readRawThreadLocalDepth(tls), "异常逃逸后 ThreadLocal 必须彻底清除")

            // 异常退出后后续分发不得被误触发
            TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("post-throw"))
            assertEquals(2, hits.get())
        } finally {
            tls.close()
        }
    }

    @Test
    @DisplayName("多线程并行下激活线程与未激活线程严格隔离，退出后各线程零残留")
    fun crossThreadIsolationUnderParallelExecution() {
        val activeHits = AtomicInteger()
        val inactiveHits = AtomicInteger()
        val tls = TestTlsDesk.create {
            lead(descriptor) { theatre ->
                val tag = theatre.arg<String>(0)
                if (tag == "active") activeHits.incrementAndGet() else inactiveHits.incrementAndGet()
            }
        }

        val activeThreads = 4
        val inactiveThreads = 4
        val iterationsPerThread = 500
        val pool = Executors.newFixedThreadPool(activeThreads + inactiveThreads)
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(activeThreads + inactiveThreads)
        val failure = AtomicReference<Throwable?>()

        try {
            repeat(activeThreads) {
                pool.submit {
                    try {
                        startGate.await()
                        tls.runActive {
                            repeat(iterationsPerThread) {
                                TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("active"))
                            }
                        }
                        if (tls.isActiveOnCurrentThread() || readRawThreadLocalDepth(tls) != null) {
                            throw AssertionError("工作线程退出后残留脏 ThreadLocal")
                        }
                        // 退出后同线程再分发不应命中
                        TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("inactive"))
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            repeat(inactiveThreads) {
                pool.submit {
                    try {
                        startGate.await()
                        repeat(iterationsPerThread) {
                            TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("inactive"))
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneGate.countDown()
                    }
                }
            }

            startGate.countDown()
            assertTrue(doneGate.await(15, TimeUnit.SECONDS), "多线程测试超时")
            failure.get()?.let { throw it }

            assertEquals(activeThreads * iterationsPerThread, activeHits.get())
            assertEquals(0, inactiveHits.get(), "未激活线程绝不能触发 ThreadLocalSuture")
        } finally {
            pool.shutdownNow()
            tls.close()
        }
    }

    @Test
    @DisplayName("保留用户自定义 where 谓词并与线程激活态逻辑与复合")
    fun composesUserPredicateWithThreadLocalActivation() {
        val hits = AtomicInteger()
        // 同时验证嵌套 @SurgeryDesk object 内部 lambda 调用点能够正确解析 holder
        val tls = TestTlsDesk.createFromLambda {
            lead(descriptor) { hits.incrementAndGet() } where { it.arg<String>(0) == "allow" }
        }

        try {
            // 未激活 + 参数匹配 -> 不触发
            TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("allow"))
            assertEquals(0, hits.get())

            tls.runActive {
                // 已激活 + 参数不匹配 -> 不触发
                TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("deny"))
                assertEquals(0, hits.get())

                // 已激活 + 参数匹配 -> 触发
                TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("allow"))
                assertEquals(1, hits.get())
            }
        } finally {
            tls.close()
        }
    }

    @Test
    @DisplayName("heal/close 后永久失活、清理注册表与 ThreadLocal，且后续 activate 不再写入脏槽位")
    fun healCleansRegistryAndPreventsFutureDirtyThreadLocal() {
        val hits = AtomicInteger()
        val tls = TestTlsDesk.create {
            lead(descriptor) { hits.incrementAndGet() }
        }

        tls.activateOnCurrentThread()
        assertTrue(tls.isActiveOnCurrentThread())
        assertTrue(tls.heal())
        assertFalse(tls.heal(), "重复 heal 应幂等返回 false")

        assertFalse(tls.isActiveOnCurrentThread())
        assertEquals(0, tls.activationDepthOnCurrentThread())
        assertNull(readRawThreadLocalDepth(tls))
        assertTrue(SurgeryRegistry.list().isEmpty())

        // heal 后再次调用 activate 必须忽略且不写入 ThreadLocal
        tls.activateOnCurrentThread()
        assertFalse(tls.isActiveOnCurrentThread())
        assertNull(readRawThreadLocalDepth(tls))

        TheatreDispatcher.dispatch("${target.signature}@LEAD", null, arrayOf("after-heal"))
        assertEquals(0, hits.get())
    }

    @Test
    @DisplayName("高并发批量创建多个 ThreadLocalSuture 时 ID 严格唯一，不发生 DuplicateId 碰撞")
    fun concurrentCreationGeneratesUniqueIds() {
        val threadCount = 8
        val perThread = 25
        val pool = Executors.newFixedThreadPool(threadCount)
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threadCount)
        val failure = AtomicReference<Throwable?>()
        val created = AtomicInteger()

        try {
            repeat(threadCount) {
                pool.submit {
                    try {
                        startGate.await()
                        repeat(perThread) {
                            val tls = TestTlsDesk.create {
                                lead(descriptor) { }
                            }
                            created.incrementAndGet()
                            tls.close()
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(15, TimeUnit.SECONDS), "并发创建 ThreadLocalSuture 超时")
            failure.get()?.let { throw it }
            assertEquals(threadCount * perThread, created.get())
            assertTrue(SurgeryRegistry.list().isEmpty())
        } finally {
            pool.shutdownNow()
        }
    }

    private fun readRawThreadLocalDepth(tls: ThreadLocalSuture): Int? {
        val field = ThreadLocalSuture::class.java.getDeclaredField("activeDepth").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val tl = field.get(tls) as ThreadLocal<Int>
        return tl.get()
    }

    @SurgeryDesk
    object TestTlsDesk {
        fun create(block: ScalpelBuilder.() -> Unit): ThreadLocalSuture = Scalpel.threadLocal(block)

        /** 覆盖在 @SurgeryDesk object 内部 lambda 中创建 ThreadLocalSuture 的边界场景。 */
        fun createFromLambda(block: ScalpelBuilder.() -> Unit): ThreadLocalSuture {
            val supplier = { Scalpel.threadLocal(block) }
            return supplier()
        }
    }
}

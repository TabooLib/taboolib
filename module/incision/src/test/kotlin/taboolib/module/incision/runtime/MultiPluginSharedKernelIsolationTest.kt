package taboolib.module.incision.runtime

import io.izzel.incision.bridge.IncisionBridge
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.tabooproject.reflex.ReflexClass
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.module.incision.IncisionBootstrap
import taboolib.module.incision.annotation.Lead
import taboolib.module.incision.annotation.Surgeon
import taboolib.module.incision.annotation.SurgeryDesk
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.api.Suture
import taboolib.module.incision.api.Theatre
import taboolib.module.incision.dsl.ScalpelBuilder
import taboolib.module.incision.dsl.SutureImpl
import taboolib.module.incision.dsl.materialize
import taboolib.module.incision.gate.AdviceProxy
import taboolib.module.incision.gate.DefaultIncisionGate
import taboolib.module.incision.lifecycle.AutoHealHandler
import taboolib.module.incision.loader.SurgeonScanner
import taboolib.module.incision.weaver.BridgeClassLoader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@DisplayName("6.5 共享核多插件隔离、优先级与生命周期绑定")
class MultiPluginSharedKernelIsolationTest {

    private val sharedTarget = MethodCoordinate("com/example/SharedService", "compute", "(Ljava/lang/String;)Ljava/lang/String;")
    private val runtimeAliasTarget = MethodCoordinate("com/example/RuntimeSharedService", "computeMapped", "(Ljava/lang/String;)Ljava/lang/String;")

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
    @DisplayName("多插件同目标共处按优先级有序触发，且 PluginContext 严格隔离不串台")
    fun twoPluginsCoexistWithPriorityAndContextIsolation() {
        val clA = IsolatedDeskClassLoader("com.example.plugina.DeskA")
        val clB = IsolatedDeskClassLoader("com.example.pluginb.DeskB")
        val holderA = clA.loadDeskInstance()
        val holderB = clB.loadDeskInstance()

        val ctxA = PluginContext(Any(), "plugin-a", clA)
        val ctxB = PluginContext(Any(), "plugin-b", clB)
        val events = CopyOnWriteArrayList<String>()

        try {
            val sutureA = ScopedContext.callWith(ctxA) {
                val builder = ScalpelBuilder().apply {
                    priority(10)
                    lead("com.example.SharedService#compute(java.lang.String)java.lang.String") {
                        events += "A-high:${ScopedContext.currentOrNull()?.pluginId}"
                    }
                    priority(1)
                    lead("com.example.SharedService#compute(java.lang.String)java.lang.String") {
                        events += "A-low:${ScopedContext.currentOrNull()?.pluginId}"
                    }
                }
                val (targets, entries) = builder.materialize("plugin-a#shared", holderA)
                entries.forEach(TheatreDispatcher::register)
                SutureImpl("plugin-a#shared", targets, holderA::class, entries).also {
                    SurgeryRegistry.register(it.id, it)
                }
            }

            val sutureB = ScopedContext.callWith(ctxB) {
                val builder = ScalpelBuilder().apply {
                    priority(20)
                    lead("com.example.SharedService#compute(java.lang.String)java.lang.String") {
                        events += "B-top:${ScopedContext.currentOrNull()?.pluginId}"
                    }
                    priority(10)
                    lead("com.example.SharedService#compute(java.lang.String)java.lang.String") {
                        events += "B-mid:${ScopedContext.currentOrNull()?.pluginId}"
                    }
                }
                val (targets, entries) = builder.materialize("plugin-b#shared", holderB)
                entries.forEach(TheatreDispatcher::register)
                SutureImpl("plugin-b#shared", targets, holderB::class, entries).also {
                    SurgeryRegistry.register(it.id, it)
                }
            }

            assertNull(ScopedContext.currentOrNull())
            TheatreDispatcher.dispatch("${sharedTarget.signature}@LEAD", null, arrayOf("payload"))
            assertNull(ScopedContext.currentOrNull(), "分发结束后不应残留 PluginContext")

            // 优先级严格降序，同优先级(10)按注册顺序 A-high -> B-mid
            assertEquals(
                listOf("B-top:plugin-b", "A-high:plugin-a", "B-mid:plugin-b", "A-low:plugin-a"),
                events.toList(),
            )

            // 卸载插件 A 后，插件 A 彻底停止触发，插件 B 保持正常工作
            events.clear()
            assertTrue(sutureA.heal())
            assertEquals(Suture.State.HEALED, sutureA.state)
            assertEquals(Suture.State.ARMED, sutureB.state)

            TheatreDispatcher.dispatch("${sharedTarget.signature}@LEAD", null, arrayOf("after-a-unload"))
            assertEquals(listOf("B-top:plugin-b", "B-mid:plugin-b"), events.toList())
        } finally {
            ctxA.close()
            ctxB.close()
        }
    }

    @Test
    @DisplayName("AutoHealHandler 按 ClassLoader 卸载插件 A 时不误伤共目标插件 B（含延迟 Suture 与运行时别名）")
    fun autoHealByClassLoaderIsolatesPluginAFromPluginB() {
        val clA = IsolatedDeskClassLoader("com.example.plugina.HealDeskA")
        val clB = IsolatedDeskClassLoader("com.example.pluginb.HealDeskB")
        val holderA = clA.loadDeskInstance()
        val holderB = clB.loadDeskInstance()

        val ctxA = PluginContext(Any(), "heal-a", clA)
        val ctxB = PluginContext(Any(), "heal-b", clB)
        val aCalls = AtomicInteger()
        val bCalls = AtomicInteger()

        try {
            val sutureA = ScopedContext.callWith(ctxA) {
                val builder = ScalpelBuilder().apply {
                    lead("com.example.SharedService#compute(java.lang.String)java.lang.String") {
                        aCalls.incrementAndGet()
                    }
                }
                val (targets, entries) = builder.materialize("heal-a#suture", holderA)
                entries.forEach(TheatreDispatcher::register)
                TheatreDispatcher.registerRuntimeAlias(runtimeAliasTarget, entries)
                SutureImpl("heal-a#suture", targets, holderA::class, entries).also {
                    SurgeryRegistry.register(it.id, it)
                }
            }

            // 插件 B 注册一个活跃 Suture 以及一个尚未进入 chain 的 deferred Suture（共用同一目标）
            val sutureBActive = ScopedContext.callWith(ctxB) {
                val builder = ScalpelBuilder().apply {
                    lead("com.example.SharedService#compute(java.lang.String)java.lang.String") {
                        bCalls.incrementAndGet()
                    }
                }
                val (targets, entries) = builder.materialize("heal-b#active", holderB)
                entries.forEach(TheatreDispatcher::register)
                SutureImpl("heal-b#active", targets, holderB::class, entries).also {
                    SurgeryRegistry.register(it.id, it)
                }
            }
            val sutureBDeferred = ScopedContext.callWith(ctxB) {
                val builder = ScalpelBuilder().apply {
                    lead("com.example.SharedService#compute(java.lang.String)java.lang.String") {
                        bCalls.incrementAndGet()
                    }
                }
                val (targets, entries) = builder.materialize("heal-b#deferred", holderB)
                // deferred: 仅在 SurgeryRegistry 登记，未注册进 TheatreDispatcher
                SutureImpl("heal-b#deferred", targets, holderB::class, entries).also {
                    SurgeryRegistry.register(it.id, it)
                }
            }

            TheatreDispatcher.dispatch("${sharedTarget.signature}@LEAD", null, arrayOf("before"))
            TheatreDispatcher.dispatch("${runtimeAliasTarget.signature}@LEAD", null, arrayOf("alias-before"))
            assertEquals(2, aCalls.get())
            assertEquals(1, bCalls.get())

            // 卸载插件 A
            val removed = AutoHealHandler.healByClassLoader(clA)
            assertTrue(removed >= 1)
            assertEquals(Suture.State.HEALED, sutureA.state)
            assertNull(SurgeryRegistry.find(sutureA.id))
            assertNull(TheatreDispatcher.findChain(runtimeAliasTarget), "插件 A 的独占运行时别名链应被彻底清理")

            // 插件 B 的活跃与 deferred Suture 必须均保持完好
            assertEquals(Suture.State.ARMED, sutureBActive.state)
            assertEquals(Suture.State.ARMED, sutureBDeferred.state)
            assertNotNull(SurgeryRegistry.find(sutureBActive.id))
            assertNotNull(SurgeryRegistry.find(sutureBDeferred.id))

            TheatreDispatcher.dispatch("${sharedTarget.signature}@LEAD", null, arrayOf("after"))
            TheatreDispatcher.dispatch("${runtimeAliasTarget.signature}@LEAD", null, arrayOf("alias-after"))
            assertEquals(2, aCalls.get(), "卸载后插件 A 切面不得再触发")
            assertEquals(2, bCalls.get(), "卸载插件 A 后插件 B 切面必须继续触发")
        } finally {
            ctxA.close()
            ctxB.close()
        }
    }

    @Test
    @DisplayName("PluginContext.close() 自动触发绑定清理并卸载对应插件切面，不影响其他插件")
    fun closingPluginContextAutomaticallyHealsOnlyThatPlugin() {
        val clA = IsolatedDeskClassLoader("com.example.plugina.CloseDeskA")
        val clB = IsolatedDeskClassLoader("com.example.pluginb.CloseDeskB")
        val holderA = clA.loadDeskInstance()
        val holderB = clB.loadDeskInstance()

        val ctxA = PluginContext(Any(), "close-a", clA)
        val ctxB = PluginContext(Any(), "close-b", clB)
        val aCalls = AtomicInteger()
        val bCalls = AtomicInteger()

        try {
            val sutureA = ScopedContext.callWith(ctxA) {
                val builder = ScalpelBuilder().apply {
                    splice("com.example.SharedService#compute(java.lang.String)java.lang.String") { t ->
                        aCalls.incrementAndGet()
                        "A:${t.resume.proceed()}"
                    }
                }
                val (targets, entries) = builder.materialize("close-a#splice", holderA)
                entries.forEach(TheatreDispatcher::register)
                SutureImpl("close-a#splice", targets, holderA::class, entries).also {
                    SurgeryRegistry.register(it.id, it)
                }
            }

            val sutureB = ScopedContext.callWith(ctxB) {
                val builder = ScalpelBuilder().apply {
                    splice("com.example.SharedService#compute(java.lang.String)java.lang.String") { t ->
                        bCalls.incrementAndGet()
                        "B:${t.resume.proceed()}"
                    }
                }
                val (targets, entries) = builder.materialize("close-b#splice", holderB)
                entries.forEach(TheatreDispatcher::register)
                SutureImpl("close-b#splice", targets, holderB::class, entries).also {
                    SurgeryRegistry.register(it.id, it)
                }
            }

            val before = TheatreDispatcher.dispatch("${sharedTarget.signature}@SPLICE", null, arrayOf("x")) { "orig" }
            assertEquals("A:B:orig", before)

            // 直接关闭 ctxA（模拟轻插件卸载或未走 DISABLE 的异常中止）
            ctxA.close()
            assertEquals(Suture.State.HEALED, sutureA.state)
            assertNull(SurgeryRegistry.find(sutureA.id))
            assertEquals(Suture.State.ARMED, sutureB.state)

            val after = TheatreDispatcher.dispatch("${sharedTarget.signature}@SPLICE", null, arrayOf("x")) { "orig" }
            assertEquals("B:orig", after)
            assertEquals(1, aCalls.get())
            assertEquals(2, bCalls.get())
        } finally {
            ctxA.close()
            ctxB.close()
        }
    }

    @Test
    @DisplayName("@Surgeon 扫描生成的 handler 在所属 PluginContext 关闭后不得继续执行")
    fun surgeonScannerHandlerSkipsExecutionAfterContextClosed() {
        val cl = object : ClassLoader(MultiPluginSharedKernelIsolationTest::class.java.classLoader) {}
        val ctx = PluginContext(Any(), "surgeon-close-plugin", cl)
        TestSurgeonFixture.reset()

        try {
            val scanner = SurgeonScanner()
            ScopedContext.runWith(ctx) {
                scanner.visitEnd(ReflexClass.of(TestSurgeonFixture::class.java))
            }

            val target = MethodCoordinate("com/example/SurgeonTarget", "run", "()V")
            val chain = TheatreDispatcher.findChain(target)
            assertNotNull(chain)
            val entry = chain!!.list().single()

            // 上下文存活时正常触发且可读取绑定上下文
            TheatreDispatcher.dispatch("${target.signature}@LEAD", null, emptyArray())
            assertEquals(1, TestSurgeonFixture.invocations.get())
            assertEquals("surgeon-close-plugin", TestSurgeonFixture.lastPluginId)

            // 关闭上下文后，即使有人直接持有 handler 闭包引用也必须短路返回 null，不得再调用 @Surgeon 方法体
            ctx.close()
            val directResult = entry.handler.invoke(DummyTheatre(target))
            assertNull(directResult)
            assertEquals(1, TestSurgeonFixture.invocations.get(), "关闭后的 PluginContext 不得再执行 @Surgeon 方法体")
        } finally {
            ctx.close()
            TestSurgeonFixture.reset()
        }
    }

    @Test
    @DisplayName("IncisionBootstrap.onDisable 遇到已关闭的 PluginContext 时不得退化触发全局 shutdownGlobal")
    fun onDisableWithAlreadyClosedContextDoesNotShutdownOtherPlugins() {
        val prevBackend = System.getProperty("taboolib.incision.backend")
        // 避免单元测试进程因 IncisionBootstrap 初始化加载全局 JVMTI native DLL 干扰同进程其他单测
        System.setProperty("taboolib.incision.backend", "instrumentation")
        val clA = IsolatedDeskClassLoader("com.example.plugina.ClosedDisableA")
        val clB = IsolatedDeskClassLoader("com.example.pluginb.AliveDisableB")
        val holderB = clB.loadDeskInstance()
        val ctxA = PluginContext(Any(), "already-closed-a", clA)
        val ctxB = PluginContext(Any(), "alive-b", clB)
        val bCalls = AtomicInteger()

        try {
            ScopedContext.runWith(ctxB) {
                val builder = ScalpelBuilder().apply {
                    lead("com.example.SharedService#compute(java.lang.String)java.lang.String") {
                        bCalls.incrementAndGet()
                    }
                }
                val (targets, entries) = builder.materialize("alive-b#lead", holderB)
                entries.forEach(TheatreDispatcher::register)
                SurgeryRegistry.register("alive-b#lead", SutureImpl("alive-b#lead", targets, holderB::class, entries))
            }

            // 先关闭 ctxA 使 ctxA.pluginClassLoader 变为 null，再进入 IncisionBootstrap.onDisable()
            ctxA.close()
            assertNull(ctxA.pluginClassLoader)
            ScopedContext.runWith(ctxA) {
                IncisionBootstrap.onDisable()
            }

            // 插件 B 的切面与注册表必须完好无损
            TheatreDispatcher.dispatch("${sharedTarget.signature}@LEAD", null, arrayOf("still-alive"))
            assertEquals(1, bCalls.get(), "已关闭上下文的 onDisable 不得波及其他存活插件")
            assertNotNull(SurgeryRegistry.find("alive-b#lead"))
        } finally {
            ctxA.close()
            ctxB.close()
            if (prevBackend == null) {
                System.clearProperty("taboolib.incision.backend")
            } else {
                System.setProperty("taboolib.incision.backend", prevBackend)
            }
        }
    }

    @Test
    @DisplayName("多插件链式 @Splice（explicitResumeRequired=true）内层调用 proceed() 不误报 ResumeMissing 且逐层包装返回值")
    fun chainedExplicitResumeSplicesPropagateWrappedResultsWithoutFalseResumeMissing() {
        val outer = AdviceEntry(
            id = "splice-outer",
            kind = AdviceKind.SPLICE,
            target = sharedTarget,
            priority = 20,
            handler = { t -> "outer(${t.resume.proceed()})" },
            explicitResumeRequired = true,
        )
        val innerVoidPassThrough = AdviceEntry(
            id = "splice-inner-void",
            kind = AdviceKind.SPLICE,
            target = sharedTarget,
            priority = 10,
            handler = { t ->
                t.resume.proceed()
                Unit
            },
            explicitResumeRequired = true,
        )
        TheatreDispatcher.register(outer)
        TheatreDispatcher.register(innerVoidPassThrough)

        val result = TheatreDispatcher.dispatch("${sharedTarget.signature}@SPLICE", null, arrayOf("v")) { "orig" }
        assertEquals("outer(orig)", result)
    }

    @Test
    @DisplayName("DefaultIncisionGate 多插件优先级排序、Bypass 短路与按 ClassLoader 卸载隔离")
    fun defaultIncisionGateMultiPluginPriorityAndIsolation() {
        val gate = DefaultIncisionGate(apiVersion = 2)
        val clA = object : ClassLoader(javaClass.classLoader) {}
        val clB = object : ClassLoader(javaClass.classLoader) {}
        val order = CopyOnWriteArrayList<String>()
        val sig = sharedTarget.signature

        val tokenA = gate.register(sig, StubAdviceProxy("a-high", "BYPASS", 100, "plugin-a", clA) {
            order += "a-high"
            "from-A"
        })
        gate.register(sig, StubAdviceProxy("b-low", "BYPASS", 10, "plugin-b", clB) {
            order += "b-low"
            "from-B"
        })
        gate.register(sig, StubAdviceProxy("b-lead", "LEAD", 200, "plugin-b", clB) {
            order += "b-lead"
            null
        })

        // b-lead(200) -> a-high(100) 返回 non-null 短路，b-low(10) 不应覆盖
        val first = gate.dispatch(sig, null, emptyArray())
        assertEquals("from-A", first)
        assertEquals(listOf("b-lead", "a-high"), order.toList())
        assertEquals(listOf("a-high"), gate.listByPlugin("plugin-a"))
        assertEquals(listOf("b-lead", "b-low"), gate.listByPlugin("plugin-b"))

        // 按 ClassLoader 卸载 A 后，B 接管生效
        order.clear()
        assertEquals(1, gate.healByClassLoader(clA))
        assertTrue(gate.listByPlugin("plugin-a").isEmpty())
        assertFalse(gate.unregister(tokenA), "已按 ClassLoader 卸载的 token 不应重复移除")

        val second = gate.dispatch(sig, null, emptyArray())
        assertEquals("from-B", second)
        assertEquals(listOf("b-lead", "b-low"), order.toList())
    }

    @Surgeon
    object TestSurgeonFixture {
        val invocations = AtomicInteger()
        @Volatile
        var lastPluginId: String? = null

        fun reset() {
            invocations.set(0)
            lastPluginId = null
        }

        @Lead("com.example.SurgeonTarget#run()")
        fun onRun(@Suppress("UNUSED_PARAMETER") theatre: Theatre) {
            invocations.incrementAndGet()
            lastPluginId = ScopedContext.currentOrNull()?.pluginId
        }
    }

    private class StubAdviceProxy(
        override val incisionId: String,
        override val kind: String,
        override val priority: Int,
        override val pluginName: String,
        private val cl: ClassLoader,
        private val action: () -> Any?,
    ) : AdviceProxy {
        override fun classLoader(): ClassLoader = cl
        override fun invoke(targetSignature: String, self: Any?, args: Array<Any?>): Any? = action()
    }

    private class DummyTheatre(override val target: MethodCoordinate) : Theatre {
        override val self: Any? = null
        override val args: Array<Any?> = emptyArray()
        override val resume: taboolib.module.incision.api.Resume
            get() = throw UnsupportedOperationException()
        override val throwable: Throwable? = null
    }

    /** 在独立 ClassLoader 中生成一个带 @SurgeryDesk + static final INSTANCE 的最小 holder 类。 */
    private class IsolatedDeskClassLoader(private val binaryName: String) :
        ClassLoader(MultiPluginSharedKernelIsolationTest::class.java.classLoader) {

        private val internalName = binaryName.replace('.', '/')

        fun loadDeskInstance(): Any {
            val cls = loadClass(binaryName)
            assertSame(this, cls.classLoader)
            return cls.getField("INSTANCE").get(null)
        }

        override fun findClass(name: String): Class<*> {
            if (name != binaryName) throw ClassNotFoundException(name)
            val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
            cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, internalName, null, "java/lang/Object", null)
            cw.visitAnnotation("L${SurgeryDesk::class.java.name.replace('.', '/')};", true).visitEnd()
            cw.visitField(
                Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
                "INSTANCE",
                "L$internalName;",
                null,
                null,
            ).visitEnd()

            val init = cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null)
            init.visitCode()
            init.visitVarInsn(Opcodes.ALOAD, 0)
            init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            init.visitInsn(Opcodes.RETURN)
            init.visitMaxs(1, 1)
            init.visitEnd()

            val clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
            clinit.visitCode()
            clinit.visitTypeInsn(Opcodes.NEW, internalName)
            clinit.visitInsn(Opcodes.DUP)
            clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, internalName, "<init>", "()V", false)
            clinit.visitFieldInsn(Opcodes.PUTSTATIC, internalName, "INSTANCE", "L$internalName;")
            clinit.visitInsn(Opcodes.RETURN)
            clinit.visitMaxs(2, 0)
            clinit.visitEnd()

            cw.visitEnd()
            val bytes = cw.toByteArray()
            return defineClass(binaryName, bytes, 0, bytes.size)
        }
    }
}

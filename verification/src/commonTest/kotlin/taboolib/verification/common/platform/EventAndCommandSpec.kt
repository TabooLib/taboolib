package taboolib.verification.common.platform

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.event.CancelableInternalEvent
import taboolib.common.event.InternalEvent
import taboolib.common.event.InternalEventBus
import taboolib.common.inject.ClassVisitorHandler
import taboolib.common.platform.ClassVisitorSchedule
import taboolib.common.platform.KernelBindings
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.Schedule
import taboolib.common.platform.command.CommandContext
import taboolib.common.platform.command.CommandStructure
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.command.component.CommandBase
import taboolib.common.platform.command.component.CommandBinder
import taboolib.common.platform.event.EventBus
import taboolib.common.platform.event.OptionalEvent
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.verification.common.CommonSandbox
import taboolib.verification.common.WithCommonSandbox
import org.tabooproject.reflex.ReflexClass
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 合并覆盖 InternalEventBus 优先级/取消/注销、@SubscribeEvent(bind) 隔离类加载器解析、
 * CommandBase DSL 路由/补全/权限，以及 CommandBinder 发送者绑定。
 */
@WithCommonSandbox
class EventAndCommandSpec {

    class DemoInternalEvent(val payload: String) : InternalEvent()
    class DemoCancelableEvent(val payload: String) : CancelableInternalEvent()
    class KernelEventA(val tag: String) : InternalEvent()
    class KernelEventB(val tag: String) : InternalEvent()

    @KernelScoped
    object KernelScopedFixture {
        val trace = CopyOnWriteArrayList<String>()
        val tickHosts = CopyOnWriteArrayList<String>()

        @SubscribeEvent
        fun handle(e: KernelEventA) {
            trace += "A:${e.tag}@${TabooLib.activeContext().pluginId}"
        }

        // 故意与上面同名重载，验证绑定 key 包含参数类型不会发生去重碰撞
        @SubscribeEvent
        fun handle(e: KernelEventB) {
            trace += "B:${e.tag}@${TabooLib.activeContext().pluginId}"
        }

        @Schedule(period = 20, async = true)
        fun tick() {
            tickHosts += TabooLib.activeContext().pluginId
        }
    }

    object PerPluginFixture {
        val trace = CopyOnWriteArrayList<String>()

        @SubscribeEvent
        fun onEvent(e: KernelEventA) {
            trace += "per:${e.tag}@${TabooLib.activeContext().pluginId}"
        }
    }

    companion object {
        val observed = CopyOnWriteArrayList<String>()
    }

    private class MemorySender(override val name: String = "tester", val perms: Set<String> = emptySet()) : ProxyCommandSender {
        val messages = ArrayList<String>()
        override var origin: Any = this
        override var isOp: Boolean = false
        override fun isOnline(): Boolean = true
        override fun sendMessage(message: String) { messages += message }
        override fun performCommand(command: String): Boolean = true
        override fun hasPermission(permission: String): Boolean = isOp || permission in perms
    }

    @Test
    fun `InternalEventBus dispatches in priority order, honors ignoreCancelled, and cancels cleanly`() {
        val trace = ArrayList<String>()
        val l1 = InternalEventBus.listen(DemoCancelableEvent::class.java, priority = 0, ignoreCancelled = false) {
            trace += "p0:${it.payload}"
            it.isCancelled = true
        }
        val l2 = InternalEventBus.listen(DemoCancelableEvent::class.java, priority = 1, ignoreCancelled = true) {
            trace += "p1-ignored"
        }
        val l3 = InternalEventBus.listen(DemoCancelableEvent::class.java, priority = 2, ignoreCancelled = false) {
            trace += "p2-always"
        }
        try {
            val event = DemoCancelableEvent("hello")
            event.call()
            assertTrue(event.isCancelled)
            assertEquals(listOf("p0:hello", "p2-always"), trace)
        } finally {
            l1.cancel()
            l2.cancel()
            l3.cancel()
        }

        var count = 0
        val listener = InternalEventBus.listen(DemoInternalEvent::class.java) { count++ }
        DemoInternalEvent("first").call()
        assertEquals(1, count)
        listener.cancel()
        DemoInternalEvent("second").call()
        assertEquals(1, count)
    }

    @Test
    fun `EventBus resolves @SubscribeEvent(bind) via plugin ClassLoader and ignores missing classes`(sandbox: CommonSandbox) {
        observed.clear()

        val customEventInternal = "com/isolated/demo/PluginOnlyEvent"
        val customEventName = customEventInternal.replace('/', '.')
        val eventBytes = buildInternalEventClass(customEventInternal)

        val listenerInternal = "com/isolated/demo/OptionalListener"
        val listenerBytes = buildOptionalListenerClass(listenerInternal, customEventName)

        val plugin = sandbox.createPlugin("OptionalEventPlugin") {
            addRawEntry("$customEventInternal.class", eventBytes)
            addRawEntry("$listenerInternal.class", listenerBytes)
        }

        var visibleToCore = true
        try {
            Class.forName(customEventName, false, EventBus::class.java.classLoader)
        } catch (_: ClassNotFoundException) {
            visibleToCore = false
        }
        assertTrue(!visibleToCore, "Precondition: $customEventName must NOT be visible to CorePool ClassLoader")

        PlatformFactory.initContext(plugin.ctx)
        ClassVisitorHandler.init(plugin.ctx)
        plugin.bootTo(LifeCycle.ENABLE)

        val eventCls = plugin.classLoader.loadClass(customEventName)
        val instance = eventCls.getConstructor(String::class.java).newInstance("secret-42") as CancelableInternalEvent
        plugin.scoped { instance.call() }

        assertEquals(listOf("read=secret-42"), observed)
        assertEquals("mutated", eventCls.getField("note").get(instance))
    }

    @Test
    fun `CommandBase DSL routes subcommands, enforces permissions, suggests completions, and CommandBinder unwraps origin`() {
        val executed = ArrayList<String>()
        val root = CommandBase().apply {
            literal("greet") {
                dynamic("target") {
                    suggestion<ProxyCommandSender> { _, _ -> listOf("alice", "bob") }
                    execute<ProxyCommandSender> { sender, ctx, _ ->
                        executed += "${sender.name}:${ctx["target"]}"
                        sender.sendMessage("hello ${ctx["target"]}")
                    }
                }
            }
            literal("secret", permission = "demo.admin") {
                execute<ProxyCommandSender> { _, _, _ -> executed += "secret" }
            }
        }
        val structure = CommandStructure("demo", emptyList(), "", "", "", "", PermissionDefault.TRUE, emptyMap(), false)

        val user = MemorySender("steve")
        assertTrue(root.execute(CommandContext(user, structure, "demo", root, false, arrayOf("greet", "alice"))))
        assertEquals(listOf("steve:alice"), executed)
        assertEquals(listOf("hello alice"), user.messages)
        assertEquals(listOf("alice"), root.suggest(CommandContext(user, structure, "demo", root, false, arrayOf("greet", "a"))))
        assertFalse(root.execute(CommandContext(user, structure, "demo", root, false, arrayOf("secret"))))

        val admin = MemorySender("op", perms = setOf("demo.admin"))
        assertTrue(root.execute(CommandContext(admin, structure, "demo", root, false, arrayOf("secret"))))
        assertEquals(listOf("steve:alice", "secret"), executed)

        // CommandBinder 解包 origin 与类型不匹配返回 null
        class NativeOrigin(val tag: String)
        val origin = NativeOrigin("console-origin")
        val proxySender = object : ProxyCommandSender {
            override val origin: Any = origin
            override val name: String = "tester"
            override var isOp: Boolean = false
            override fun isOnline(): Boolean = true
            override fun sendMessage(message: String) {}
            override fun performCommand(command: String): Boolean = true
            override fun hasPermission(permission: String): Boolean = true
        }
        val ctx = CommandContext(proxySender, structure, "demo", root, false, emptyArray())
        assertEquals(proxySender, object : CommandBinder<ProxyCommandSender>(ProxyCommandSender::class.java) {}.cast(ctx))
        assertEquals(origin, object : CommandBinder<NativeOrigin>(NativeOrigin::class.java) {}.cast(ctx))
        assertNull(object : CommandBinder<Int>(Int::class.javaObjectType) {}.cast(ctx))
    }

    @Test
    fun `KernelScoped deduplicates events, overloaded methods, and schedules across plugins with host handoff`(sandbox: CommonSandbox) {
        KernelHooks.resetForTesting()
        KernelBindings.resetForTesting()
        KernelScopedFixture.trace.clear()
        KernelScopedFixture.tickHosts.clear()
        PerPluginFixture.trace.clear()

        class RecordingExecutor(val ownerId: String) : PlatformExecutor {
            val activeTasks = CopyOnWriteArrayList<PlatformExecutor.PlatformRunnable>()
            val cancelledCount = AtomicInteger(0)
            override fun start() {}
            override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
                activeTasks += runnable
                return object : PlatformExecutor.PlatformTask {
                    override fun cancel() {
                        if (activeTasks.remove(runnable)) {
                            cancelledCount.incrementAndGet()
                        }
                    }
                }
            }
            fun runAll() {
                for (r in activeTasks) {
                    r.executor(object : PlatformExecutor.PlatformTask {
                        override fun cancel() {}
                    })
                }
            }
        }

        val alpha = sandbox.createPlugin("KernelAlpha")
        val beta = sandbox.createPlugin("KernelBeta")
        val execA = RecordingExecutor("KernelAlpha")
        val execB = RecordingExecutor("KernelBeta")
        PlatformFactory.registerService<PlatformExecutor>(execA, alpha.ctx)
        PlatformFactory.registerService<PlatformExecutor>(execB, beta.ctx)

        val bus = EventBus()
        val scheduler = ClassVisitorSchedule()
        val kernelReflex = ReflexClass.of(KernelScopedFixture::class.java)
        val perPluginReflex = ReflexClass.of(PerPluginFixture::class.java)

        fun visitAll(plugin: CommonSandbox.MountedPlugin) {
            plugin.scoped {
                for (m in kernelReflex.structure.methods) {
                    bus.visit(m, kernelReflex)
                    scheduler.visit(m, kernelReflex)
                }
                for (m in perPluginReflex.structure.methods) {
                    bus.visit(m, perPluginReflex)
                }
            }
        }

        try {
            KernelHooks.onPluginAttach(alpha.ctx)
            KernelHooks.onPluginAttach(beta.ctx)
            visitAll(alpha)
            visitAll(beta)

            // @KernelScoped 双插件仅挂载 1 份（且同名重载 handle(A)/handle(B) 均独立生效），普通注解仍每插件 1 份（共 2 份）
            KernelEventA("v1").call()
            KernelEventB("v1").call()
            assertEquals(listOf("A:v1@KernelAlpha", "B:v1@KernelAlpha"), KernelScopedFixture.trace)
            assertEquals(listOf("per:v1@KernelAlpha", "per:v1@KernelBeta"), PerPluginFixture.trace)
            assertEquals(1, execA.activeTasks.size, "@KernelScoped @Schedule 只能挂载在当前宿主 alpha 上 1 份")
            assertEquals(0, execB.activeTasks.size, "非宿主 beta 不应重复挂载 @KernelScoped @Schedule")

            // 宿主 alpha 卸载 -> 自动无缝交接至 beta
            KernelScopedFixture.trace.clear()
            PerPluginFixture.trace.clear()
            KernelHooks.onPluginDetach(alpha.ctx)
            alpha.ctx.close()

            assertEquals(0, execA.activeTasks.size)
            assertEquals(1, execA.cancelledCount.get())
            assertEquals(1, execB.activeTasks.size, "宿主交接后 @Schedule 应平滑迁移至 beta")

            KernelEventA("v2").call()
            KernelEventB("v2").call()
            assertEquals(listOf("A:v2@KernelBeta", "B:v2@KernelBeta"), KernelScopedFixture.trace)
            assertEquals(listOf("per:v2@KernelBeta"), PerPluginFixture.trace)
            beta.scoped { execB.runAll() }
            assertEquals(listOf("KernelBeta"), KernelScopedFixture.tickHosts)

            // 最后一个插件 beta 卸载 -> 全服事件与定时任务全部注销清理
            KernelScopedFixture.trace.clear()
            KernelHooks.onPluginDetach(beta.ctx)
            beta.ctx.close()

            assertEquals(0, execB.activeTasks.size)
            assertEquals(1, execB.cancelledCount.get())
            KernelEventA("v3").call()
            KernelEventB("v3").call()
            assertTrue(KernelScopedFixture.trace.isEmpty(), "末插件卸载后 @KernelScoped 监听器必须完全注销")
        } finally {
            KernelBindings.resetForTesting()
            KernelHooks.resetForTesting()
        }
    }

    private fun buildInternalEventClass(internalName: String): ByteArray {
        val superName = CancelableInternalEvent::class.java.name.replace('.', '/')
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, superName, null)
        cw.visitField(Opcodes.ACC_PUBLIC, "note", "Ljava/lang/String;", null, null).visitEnd()
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/lang/String;)V", null, null)
        mv.visitCode()
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitFieldInsn(Opcodes.PUTFIELD, internalName, "note", "Ljava/lang/String;")
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun buildOptionalListenerClass(internalName: String, bindEventName: String): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        val subscribeDesc = "L${SubscribeEvent::class.java.name.replace('.', '/')};"
        val optionalDesc = "L${OptionalEvent::class.java.name.replace('.', '/')};"
        val optionalInternal = OptionalEvent::class.java.name.replace('.', '/')
        val companionInternal = Companion::class.java.name.replace('.', '/')
        val specInternal = EventAndCommandSpec::class.java.name.replace('.', '/')

        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "onEvent", "($optionalDesc)V", null, null).apply {
            visitAnnotation(subscribeDesc, true).apply {
                visit("bind", bindEventName)
                visitEnd()
            }
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitLdcInsn("note")
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, optionalInternal, "read", "(Ljava/lang/String;)Ljava/lang/Object;", false)
            visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String")
            visitVarInsn(Opcodes.ASTORE, 1)
            visitFieldInsn(Opcodes.GETSTATIC, specInternal, "Companion", "L$companionInternal;")
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, companionInternal, "getObserved", "()Ljava/util/concurrent/CopyOnWriteArrayList;", false)
            visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder")
            visitInsn(Opcodes.DUP)
            visitLdcInsn("read=")
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "(Ljava/lang/String;)V", false)
            visitVarInsn(Opcodes.ALOAD, 1)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/CopyOnWriteArrayList", "add", "(Ljava/lang/Object;)Z", false)
            visitInsn(Opcodes.POP)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitLdcInsn("note")
            visitLdcInsn("mutated")
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, optionalInternal, "write", "(Ljava/lang/String;Ljava/lang/Object;)V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "onMissing", "($optionalDesc)V", null, null).apply {
            visitAnnotation(subscribeDesc, true).apply {
                visit("bind", "com.does.not.ExistEvent")
                visitEnd()
            }
            visitCode()
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
    }
}

package taboolib.module.incision.weaver

import io.izzel.incision.bridge.IncisionBridge
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.tabooproject.reflex.ReflexClass
import taboolib.module.incision.annotation.*
import taboolib.module.incision.api.Anchor
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.api.Theatre
import taboolib.module.incision.loader.SurgeonScanner
import taboolib.module.incision.runtime.*
import taboolib.module.incision.weaver.site.LocalSlot
import taboolib.module.incision.weaver.site.SiteSelection
import taboolib.module.incision.weaver.site.SiteSpec

/** 无 Bukkit / MC / agent。直接定义真实 class，故意不生成 LocalVariableTable。 */
class SliceLocalTest {
    private val target = MethodCoordinate("sample/Selected", "run", "(I)J")

    @Surgeon
    object Observer {
        val seen = mutableListOf<List<Any?>>()

        @Graft(scope = "sample.Selected#run(int)long", site = Site(Anchor.INVOKE, Selector(name = "probe")))
        @Slice(from = Site(Anchor.INVOKE, Selector(name = "start")), to = Site(Anchor.INVOKE, Selector(name = "end")))
        fun observe(ctx: Theatre, @Local(1) wide: Long, @Local(3) text: String) {
            seen.add(ctx.args.toList() + wide + text)
        }

        @Graft(scope = "sample.Selected#run(int)long", site = Site(Anchor.RETURN))
        fun localOnly(ctx: Theatre, @Local(1, "J") wide: Long) {
            seen.add(ctx.args.toList() + wide)
        }
    }

    @AfterEach
    fun clear() {
        TheatreDispatcher.clear()
        IncisionBridge.unregisterLocalDispatcher(TheatreDispatcher::class.java.classLoader)
        Observer.seen.clear()
    }

    @Test
    fun `scan slice before ordinal and capture wide and reference slots without changing original return`() {
        runObserver("observe")
        assertEquals(listOf(listOf(9, 13L, "inside")), Observer.seen)
    }

    @Test
    fun `local without slice reads current slot at return`() {
        runObserver("localOnly")
        assertEquals(listOf(listOf<Any?>(9, 27L)), Observer.seen)
    }

    private fun runObserver(name: String) {
        CanonicalBridge.bind(IncisionBridge::class.java)
        IncisionBridge.registerLocalDispatcher(TheatreDispatcher::class.java)
        // 只编译声明，不安装全局 transformer；否则 defineClass 会再次修改已手动织入的字节码。
        val holder = ReflexClass.of(Observer::class.java)
        val method = holder.structure.methods.single { it.name == name }
        val entry = SurgeonScanner().buildEntries("slice", 0, true, holder, Observer, method).single()
        TheatreDispatcher.register(entry)
        val site = entry.siteSpec!!
        val bytes = fixture(site.copy().inheritSelection(site))
        val loader = object : ClassLoader(javaClass.classLoader) {
            fun define() = defineClass("sample.Selected", bytes, 0, bytes.size)
        }
        assertEquals(27L, loader.define().getMethod("run", Integer.TYPE).invoke(null, 9))
    }

    @Test
    fun `missing or inverted bounds and invalid local loads reject before publishing bytecode`() {
        val site = SiteSpec(Anchor.INVOKE, namePattern = "probe", ordinal = 1, target = target, kind = AdviceKind.GRAFT)
        val start = site.copy(namePattern = "start", ordinal = 0)
        val end = start.copy(namePattern = "end")
        for (bounds in listOf(end to start, start to end.copy(namePattern = "missing"))) {
            assertThrows(IllegalStateException::class.java) { fixture(site.copy().select(SiteSelection(bounds, emptyList()))) }
        }
        for (local in listOf(LocalSlot(1, Type.INT_TYPE), LocalSlot(2, Type.LONG_TYPE), LocalSlot(99, Type.DOUBLE_TYPE))) {
            assertThrows(IllegalStateException::class.java) { fixture(site.copy().select(SiteSelection(null, listOf(local)))) }
        }
    }

    private fun fixture(site: SiteSpec): ByteArray {
        val out = ClassWriter(ClassWriter.COMPUTE_FRAMES)
        out.visit(V1_8, ACC_PUBLIC, target.owner, null, "java/lang/Object", null)
        val flags = ACC_PUBLIC or ACC_STATIC
        for (name in listOf("probe", "start", "end")) {
            out.visitMethod(flags, name, "()V", null, null).apply {
                visitCode(); visitInsn(RETURN); visitMaxs(0, 0); visitEnd()
            }
        }
        val sink = out.visitMethod(flags, target.name, target.descriptor, null, null)
        val mv = SiteWeaver(listOf(site)).wrapMethod(ASM9, sink, flags, target.name, target.descriptor)
        fun call(name: String) = mv.visitMethodInsn(INVOKESTATIC, target.owner, name, "()V", false)
        mv.visitCode()
        call("probe") // 尚未定义局部；错误地在范围外计数会导致验证失败。
        call("start")
        mv.visitLdcInsn(13L); mv.visitVarInsn(LSTORE, 1)
        mv.visitLdcInsn("inside"); mv.visitVarInsn(ASTORE, 3)
        call("probe")
        mv.visitLdcInsn(27L); mv.visitVarInsn(LSTORE, 1)
        call("probe"); call("end"); call("probe")
        mv.visitVarInsn(LLOAD, 1); mv.visitInsn(LRETURN)
        mv.visitMaxs(2, 4); mv.visitEnd(); out.visitEnd()
        return out.toByteArray()
    }
}

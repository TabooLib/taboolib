package taboolib.module.incision.weaver

import io.izzel.incision.bridge.IncisionBridge
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes.*
import org.tabooproject.reflex.ReflexClass
import taboolib.module.incision.annotation.*
import taboolib.module.incision.api.Anchor
import taboolib.module.incision.api.LocalRef
import taboolib.module.incision.api.Theatre
import taboolib.module.incision.dsl.*
import taboolib.module.incision.loader.SurgeonScanner
import taboolib.module.incision.runtime.AdviceEntry
import taboolib.module.incision.runtime.CanonicalBridge
import taboolib.module.incision.runtime.TheatreDispatcher
import taboolib.module.incision.weaver.site.SiteSpec
import taboolib.module.incision.weaver.site.SiteWire
import taboolib.module.incision.weaver.site.pattern.InsnStep
import taboolib.module.incision.weaver.site.pattern.SitePattern

private const val HOST = "fixture.Example#calculate(int)int"

class SiteEditsTest {
    @Surgeon
    object Handlers {
        var saved: LocalRef<Int>? = null

        @ModifyConstant(HOST, "6")
        fun change(value: Int): Int = value + 1

        @ModifyVariable(HOST, Site(Anchor.INVOKE), Local(name = "score"))
        fun double(value: Int): Int = value * 2

        @Graft(scope = HOST, site = Site(Anchor.INVOKE))
        fun adjust(ctx: Theatre, @Local(ordinal = 1) score: LocalRef<Int>) {
            saved = score
            score.value += ctx.argOrThrow<Int>(0)
        }
    }

    @AfterEach
    fun clear() {
        TheatreDispatcher.clear()
        IncisionBridge.unregisterLocalDispatcher(TheatreDispatcher::class.java.classLoader)
        Handlers.saved = null
    }

    private fun annotated(vararg names: String): List<AdviceEntry> {
        val holder = ReflexClass.of(Handlers::class.java)
        return names.map { name ->
            val method = holder.structure.methods.single { it.name == name }
            SurgeonScanner().buildEntries(name, 0, true, holder, Handlers, method).single()
        }
    }

    private fun dsl(block: ScalpelBuilder.() -> Unit) = ScalpelBuilder().apply(block).materialize("fixture", this).second

    @Test
    fun `annotation constant then named variable then ordinal ref writes once and expires`() {
        val method = load(annotated("change", "double", "adjust"))
        assertEquals(17, method.invoke(null, 3))
        assertThrows(IllegalStateException::class.java) { Handlers.saved!!.value }
        TheatreDispatcher.clear()
        assertEquals(6, method.invoke(null, 3))
    }

    @Test
    fun `DSL slice and local without debug names plus cooperative group`() {
        val group = MatchGroup("constants", min = 1, max = 1)
        val entries = dsl {
            modifyConstant(HOST, 99, minMatches = 0, group = group) { error("unreachable") }
            modifyConstant(HOST, 6, minMatches = 0, group = group) { it + 2 }
            modifyVariable<Int>(HOST, Site(Anchor.INVOKE), Local(1, "I")) { it * 3 }
            graft(HOST, Site(Anchor.INVOKE), listOf(Local(ordinal = 1, descriptor = "I", writable = true)),
                Slice(Site(Anchor.HEAD), Site(Anchor.RETURN))) { _, values ->
                @Suppress("UNCHECKED_CAST") val value = values.single() as LocalRef<Int>
                value.value++
            }
        }
        assertEquals(25, load(entries, debug = false).invoke(null, 3))
    }

    @Test
    fun `multiple edits compose in plan order and preserve deeper stack values for wide and string literals`() {
        val seen = mutableListOf<Any>()
        val entries = dsl {
            modifyConstant(HOST, 6) { it + 1 }
            modifyConstant(HOST, 6) { it * 2 }
            modifyConstant(HOST, 1L) { it + 7L }
            modifyConstant(HOST, 1L) { seen.add(it); it }
            modifyConstant(HOST, "abc") { "abc!" }
            modifyConstant(HOST, "abc") { seen.add(it); it }
        }
        assertEquals(14, load(entries).invoke(null, 3))
        assertEquals(listOf(8L, "abc!"), seen)
    }

    @Test
    fun `ambiguous type missing debug name and too many group matches reject`() {
        val ambiguous = dsl { modifyVariable<Int>(HOST, Site(Anchor.INVOKE), Local(descriptor = "I")) { it } }
        assertThrows(IllegalStateException::class.java) { load(ambiguous) }
        assertThrows(IllegalStateException::class.java) { load(annotated("double"), debug = false) }
        val group = dsl {
            repeat(2) { modifyConstant(HOST, 6, group = MatchGroup("one")) { it } }
        }
        assertThrows(IllegalStateException::class.java) { load(group) }
    }

    @Test
    fun `wire keeps all public pattern variants and rejects unknown versions`() {
        val original = annotated("change").single().siteSpec!!
        for (pattern in listOf(SitePattern.FieldAccess("O", "x", "I"), SitePattern.MethodCall("O", "x", "()V"),
            SitePattern.TypeAlloc("O"), SitePattern.Anywhere(Anchor.THROW), SitePattern.OpcodeSeq(listOf(InsnStep(ICONST_0))))) {
            val input = original.copy(pattern = pattern)
            assertEquals(input, SiteWire.decode(SiteWire.encode(input)))
        }
        assertThrows(IllegalArgumentException::class.java) { SiteWire.decode(mapOf("version" to -1)) }
    }

    private fun load(entries: List<AdviceEntry>, debug: Boolean = true): java.lang.reflect.Method {
        CanonicalBridge.bind(IncisionBridge::class.java)
        IncisionBridge.registerLocalDispatcher(TheatreDispatcher::class.java)
        val specs = entries.map { entry ->
            val original = entry.siteSpec!!
            SiteWire.decode(SiteWire.encode(original)).also {
                assertEquals(original, it)
                assertEquals(original.selection, it.selection)
            }
        }
        val bytes = fixture(specs, debug)
        entries.forEach { TheatreDispatcher.register(it) }
        return object : ClassLoader(javaClass.classLoader) {
            fun define() = defineClass("fixture.Example", bytes, 0, bytes.size)
        }.define().getMethod("calculate", Integer.TYPE)
    }

    private fun fixture(specs: List<SiteSpec>, debug: Boolean): ByteArray {
        val out = ClassWriter(ClassWriter.COMPUTE_FRAMES)
        val flags = ACC_PUBLIC or ACC_STATIC
        out.visit(V1_8, ACC_PUBLIC, "fixture/Example", null, "java/lang/Object", null)
        out.visitMethod(flags, "probe", "()V", null, null).apply {
            visitCode(); visitInsn(RETURN); visitMaxs(0, 0); visitEnd()
        }
        val sink = out.visitMethod(flags, "calculate", "(I)I", null, null)
        SiteWeaver(specs).wrapMethod(ASM9, sink, flags, "calculate", "(I)I").apply {
            val begin = Label(); val end = Label()
            visitCode()
            visitIntInsn(BIPUSH, 6)
            visitInsn(LCONST_1); visitInsn(POP2)
            visitLdcInsn("abc"); visitInsn(POP)
            visitVarInsn(ISTORE, 1); visitLabel(begin)
            visitMethodInsn(INVOKESTATIC, "fixture/Example", "probe", "()V", false)
            visitVarInsn(ILOAD, 1); visitInsn(IRETURN); visitLabel(end)
            if (debug) visitLocalVariable("score", "I", null, begin, end, 1)
            visitMaxs(3, 2); visitEnd()
        }
        out.visitEnd()
        return out.toByteArray()
    }
}

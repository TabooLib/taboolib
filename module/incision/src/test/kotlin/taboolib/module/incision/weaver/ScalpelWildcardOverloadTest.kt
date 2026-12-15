package taboolib.module.incision.weaver

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.LdcInsnNode
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.remap.NoopResolver
import taboolib.module.incision.runtime.AdviceEntry
import taboolib.module.incision.runtime.AdviceKind
import taboolib.module.incision.runtime.BodiesBindings
import taboolib.module.incision.runtime.TheatreDispatcher

/**
 * 与 #740 同类：通配声明 `measure(*)` 命中多个同名重载时，
 * 每个重载必须写入自己的具体签名，并为每个重载生成、绑定独立的原方法体。
 */
@DisplayName("Scalpel 通配声明命中同名重载")
class ScalpelWildcardOverloadTest {

    open class WildFixture {
        fun measure(value: Int): Int = value * 3
        fun measure(value: String): String = "<$value>"
        fun other(): Int = 0
    }

    private val owner = Type.getInternalName(WildFixture::class.java)
    private val wildcard = MethodCoordinate(owner, "measure", "(*)")
    private val intSig = "$owner.measure(I)I"
    private val textSig = "$owner.measure(Ljava/lang/String;)Ljava/lang/String;"

    @AfterEach
    fun cleanup() {
        TheatreDispatcher.clear()
    }

    private fun bytes(): ByteArray =
        WildFixture::class.java.getResourceAsStream("/$owner.class")!!.use { it.readBytes() }

    private fun weave(): ByteArray {
        val weaver = Scalpel(
            resolver = NoopResolver,
            targetsByOwner = mapOf(owner to listOf(Scalpel.AdviceTargetSpec(wildcard, setOf(AdviceKind.SPLICE)))),
        )
        Scalpel.currentTransformLoader.set(WildFixture::class.java.classLoader)
        try {
            return weaver.weave(bytes())
        } finally {
            Scalpel.currentTransformLoader.remove()
        }
    }

    @Test
    fun `each overload emits its concrete dispatch signature`() {
        val node = ClassNode(Opcodes.ASM9)
        ClassReader(weave()).accept(node, 0)
        fun ldcs(desc: String) = node.methods.single { it.name == "measure" && it.desc == desc }
            .instructions.filterIsInstance<LdcInsnNode>().mapNotNull {
                when (val key = it.cst) {
                    is String -> key
                    is Int -> taboolib.module.incision.runtime.CanonicalBridge.routeSignature(key)
                    else -> null
                }
            }
        assertTrue("$intSig@SPLICE" in ldcs("(I)I"), "int 重载应写入具体签名: ${ldcs("(I)I")}")
        assertTrue("$textSig@SPLICE" in ldcs("(Ljava/lang/String;)Ljava/lang/String;"))
        val otherLdcs = node.methods.single { it.name == "other" }.instructions.filterIsInstance<LdcInsnNode>()
        assertTrue(otherLdcs.isEmpty(), "不同名方法不应被织入")
    }

    @Test
    fun `wildcard splice proceeds into the matching overload body`() {
        val calls = ArrayList<String>()
        val entry = AdviceEntry(
            id = "wild-splice",
            kind = AdviceKind.SPLICE,
            target = wildcard,
            priority = 0,
            handler = { theatre ->
                calls += theatre.target.descriptor
                "r:" + theatre.resume.proceed()
            },
        )
        TheatreDispatcher.register(entry)
        weave()

        val loader = WildFixture::class.java.classLoader
        assertNotNull(BodiesBindings.lookup(loader, owner, intSig))
        assertNotNull(BodiesBindings.lookup(loader, owner, textSig))

        val self = WildFixture()
        assertEquals("r:21", TheatreDispatcher.dispatch("$intSig@SPLICE", self, arrayOf(7)))
        assertEquals("r:<x>", TheatreDispatcher.dispatch("$textSig@SPLICE", self, arrayOf("x")))
        assertEquals(listOf("(I)I", "(Ljava/lang/String;)Ljava/lang/String;"), calls)

        TheatreDispatcher.unregister(wildcard, entry.id)
        assertEquals(null, TheatreDispatcher.dispatch("$intSig@SPLICE", self, arrayOf(7)))
    }

    @Test
    fun `runtime wildcard alias registered after weave reaches concrete chain`() {
        // 模拟 remap：织入时尚无条目，运行时通配别名在 installWeaver 成功后才注册。
        weave()
        var hits = 0
        val entry = AdviceEntry("late-alias", AdviceKind.LEAD, wildcard, 0, { hits++; null })
        TheatreDispatcher.registerRuntimeAlias(wildcard, listOf(entry))
        TheatreDispatcher.dispatch("$intSig@LEAD", WildFixture(), arrayOf(1))
        TheatreDispatcher.dispatch("$textSig@LEAD", WildFixture(), arrayOf("x"))
        assertEquals(2, hits)
    }

    @Test
    fun `body resolves for subclass instance defined in another loader`() {
        TheatreDispatcher.register(
            AdviceEntry("sub-splice", AdviceKind.SPLICE, wildcard, 0, { t -> "s:" + t.resume.proceed() })
        )
        weave()
        // 子类定义在独立 loader，owner 在测试 loader；绑定记录在 owner 的 defining loader 下。
        val subName = "taboolib/module/incision/weaver/WildSub"
        val cw = org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_FRAMES)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, subName, null, owner, null)
        cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode(); visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, owner, "<init>", "()V", false)
            visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
        }
        cw.visitEnd()
        val bytes = cw.toByteArray()
        val child = object : ClassLoader(WildFixture::class.java.classLoader) {
            fun define(): Class<*> = defineClass(subName.replace('/', '.'), bytes, 0, bytes.size)
        }
        val sub = child.define().getConstructor().newInstance()
        assertEquals("s:21", TheatreDispatcher.dispatch("$intSig@SPLICE", sub, arrayOf(7)))
    }

    private fun weaveWith(vararg specs: Scalpel.AdviceTargetSpec): ByteArray {
        val weaver = Scalpel(resolver = NoopResolver, targetsByOwner = mapOf(owner to specs.toList()))
        Scalpel.currentTransformLoader.set(WildFixture::class.java.classLoader)
        try {
            return weaver.weave(bytes())
        } finally {
            Scalpel.currentTransformLoader.remove()
        }
    }

    @Test
    fun `unchanged overload body is reused across plans`() {
        val loader = WildFixture::class.java.classLoader
        val intSpec = Scalpel.AdviceTargetSpec(MethodCoordinate(owner, "measure", "(I)I"), setOf(AdviceKind.SPLICE))
        val textSpec = Scalpel.AdviceTargetSpec(
            MethodCoordinate(owner, "measure", "(Ljava/lang/String;)Ljava/lang/String;"), setOf(AdviceKind.SPLICE)
        )
        weaveWith(intSpec)
        val first = BodiesBindings.lookup(loader, owner, intSig)
        assertNotNull(first)
        // 分批安装另一个重载：int 重载的 body 未变化，必须复用同一个伴生类（共享运行时只加载一份）
        weaveWith(intSpec, textSpec)
        assertEquals(first, BodiesBindings.lookup(loader, owner, intSig))
        val text = BodiesBindings.lookup(loader, owner, textSig)
        assertNotNull(text)
        assertTrue(text != first, "不同重载应各自拥有伴生类")
        // 重复安装同一计划不产生新类
        weaveWith(intSpec, textSpec)
        assertEquals(text, BodiesBindings.lookup(loader, owner, textSig))
    }

    @Test
    fun `partial wildcard does not attach to non matching overload chain`() {
        val textCoord = MethodCoordinate(owner, "measure", "(Ljava/lang/String;)Ljava/lang/String;")
        val intCoord = MethodCoordinate(owner, "measure", "(I)I")
        var hits = 0
        TheatreDispatcher.register(AdviceEntry("exact-int", AdviceKind.LEAD, intCoord, 0, { null }))
        TheatreDispatcher.register(AdviceEntry("exact-text", AdviceKind.LEAD, textCoord, 0, { null }))
        TheatreDispatcher.register(
            AdviceEntry("int-any-ret", AdviceKind.LEAD, MethodCoordinate(owner, "measure", "(I)*"), 0, { hits++; null })
        )
        TheatreDispatcher.dispatch("${textCoord.signature}@LEAD", WildFixture(), arrayOf("x"))
        assertEquals(0, hits, "(I)* 不应挂到 String 重载链")
        TheatreDispatcher.dispatch("${intCoord.signature}@LEAD", WildFixture(), arrayOf(1))
        assertEquals(1, hits)
    }
}

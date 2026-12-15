package taboolib.module.incision.weaver

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Type
import org.objectweb.asm.Opcodes.ACC_PRIVATE
import org.objectweb.asm.Opcodes.ACC_PUBLIC
import org.objectweb.asm.Opcodes.ACC_STATIC
import org.objectweb.asm.Opcodes.ALOAD
import org.objectweb.asm.Opcodes.ARETURN
import org.objectweb.asm.Opcodes.DUP
import org.objectweb.asm.Opcodes.IADD
import org.objectweb.asm.Opcodes.ICONST_1
import org.objectweb.asm.Opcodes.ICONST_3
import org.objectweb.asm.Opcodes.ILOAD
import org.objectweb.asm.Opcodes.IMUL
import org.objectweb.asm.Opcodes.INVOKEVIRTUAL
import org.objectweb.asm.Opcodes.GETFIELD
import org.objectweb.asm.Opcodes.ICONST_0
import org.objectweb.asm.Opcodes.INVOKESPECIAL
import org.objectweb.asm.Opcodes.IRETURN
import org.objectweb.asm.Opcodes.PUTFIELD
import org.objectweb.asm.Opcodes.RETURN
import org.objectweb.asm.Opcodes.V1_8
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode

/**
 * BodiesClassGenerator 回归测试。
 *
 * 覆盖两个曾导致 `XXX$$IncisionBodies` 在 defineClass 阶段抛 ClassFormatError 的缺陷：
 *
 * Bug 1（跨插件 native 绑定）：
 *   side-car 曾直接调用各插件副本的 JvmtiBackend.nFieldGet。native image 只能绑定一个
 *   ClassLoader，第二个插件会在 proceed() 时抛 UnsatisfiedLinkError。修复：private 字段访问
 *   统一调用 bootstrap/system ClassLoader 中不重定位的 IncisionBridge 反射入口。
 *
 * Bug 2（Illegal method name）：
 *   当被 @Splice 的目标方法是构造函数 `<init>` / 静态初始化 `<clinit>` 时，
 *   body 方法名曾直接拼成 `<init>$body`，含非法字符 `<` `>`，defineClass 抛 `Illegal method name`。
 *   修复：跳过 `<init>` / `<clinit>` 的 body 生成（其方法体含 super()/this() INVOKESPECIAL，
 *   本就无法在 static 上下文安全复制，运行期由 IncisionBridge.dispatch 兜底）。
 */
@DisplayName("BodiesClassGenerator 非法名回归")
class BodiesClassGeneratorTest {

    private val ownerInternal = "taboolib/module/incision/weaver/sample/SampleTarget"
    private val getValueBody = BodiesClassGenerator.bodyMethodName("getValue", "()I")

    /**
     * 构造一个用于测试的目标类字节码：
     * - 私有字段 `private int value`
     * - 构造函数 `<init>(int)`：super() + this.value = arg（含 INVOKESPECIAL super.<init>）
     * - 实例方法 `getValue()I`：return this.value（含 GETFIELD private 字段）
     * - 静态方法 `staticHelper()I`：return 0
     */
    private fun buildSampleTargetBytes(): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        cw.visit(V1_8, ACC_PUBLIC, ownerInternal, null, "java/lang/Object", null)

        cw.visitField(ACC_PRIVATE, "value", "I", null, null).visitEnd()

        // 构造函数 <init>(I)V
        cw.visitMethod(ACC_PUBLIC, "<init>", "(I)V", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitVarInsn(ALOAD, 0)
            visitVarInsn(org.objectweb.asm.Opcodes.ILOAD, 1)
            visitFieldInsn(PUTFIELD, ownerInternal, "value", "I")
            visitInsn(RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }

        // 实例方法 getValue()I
        cw.visitMethod(ACC_PUBLIC, "getValue", "()I", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitFieldInsn(GETFIELD, ownerInternal, "value", "I")
            visitInsn(IRETURN)
            visitMaxs(0, 0)
            visitEnd()
        }

        // 静态方法 staticHelper()I
        cw.visitMethod(ACC_STATIC or ACC_PUBLIC, "staticHelper", "()I", null, null).apply {
            visitCode()
            visitInsn(ICONST_0)
            visitInsn(IRETURN)
            visitMaxs(0, 0)
            visitEnd()
        }

        cw.visitEnd()
        return cw.toByteArray()
    }

    /** 简易类加载器：仅用于把生成的字节定义成 Class，触发 JVM 名称校验 */
    private class ByteClassLoader : ClassLoader(BodiesClassGeneratorTest::class.java.classLoader) {
        fun define(name: String, bytes: ByteArray): Class<*> = defineClass(name, bytes, 0, bytes.size)
    }

    private fun readNode(bytes: ByteArray): ClassNode {
        val node = ClassNode()
        ClassReader(bytes).accept(node, 0)
        return node
    }

    // ===== Bug 2：构造函数 / 静态初始化 不得生成非法方法名 =====

    @Test
    @DisplayName("目标含 <init> 时跳过 body 生成，绝不产生非法方法名 <init>\$body")
    fun constructorTargetDoesNotProduceIllegalMethodName() {
        val bytes = generate(
            buildSampleTargetBytes(),
            targetMethods = setOf("<init>" to "(I)V")
        )
        // 仅有 <init> 一个目标且被跳过 → 没有任何可生成的 body → 返回 null
        assertNull(bytes, "仅构造函数作为目标时应无 body 生成，返回 null")
    }

    @Test
    @DisplayName("<init> 与普通方法混合时，仅普通方法生成 body，且无 <init>\$body")
    fun mixedTargetsSkipConstructorOnly() {
        val bytes = generate(
            buildSampleTargetBytes(),
            targetMethods = setOf("<init>" to "(I)V", "getValue" to "()I")
        )
        assertNotNull(bytes, "存在普通方法目标时应生成 bodies 类")

        val node = readNode(bytes!!)
        val methodNames = node.methods.map { it.name }
        // 不允许出现任何含 '<' '>' 的非法方法名
        assertFalse(
            methodNames.any { it.contains('<') || it.contains('>') },
            "生成的 bodies 方法名不得包含 '<' '>'，实际: $methodNames"
        )
        assertTrue(methodNames.contains(getValueBody), "普通方法应生成 $getValueBody，实际: $methodNames")
        assertFalse(methodNames.any { it.startsWith("<init>") }, "绝不允许生成 <init>\$body")
    }

    @Test
    @DisplayName("生成的 bodies 类可被 defineClass 加载，不抛 ClassFormatError")
    fun generatedBodiesClassIsLoadable() {
        val bytes = generate(
            buildSampleTargetBytes(),
            targetMethods = setOf("<init>" to "(I)V", "getValue" to "()I")
        )
        assertNotNull(bytes)
        val node = readNode(bytes!!)
        // defineClass 会触发 JVM 对类名/方法名/常量引用的合法性校验
        assertDoesNotThrow {
            ByteClassLoader().define(node.name.replace('/', '.'), bytes)
        }
    }

    // ===== Bug 1：side-car 私有字段访问必须经过 canonical Bridge =====

    @Test
    @DisplayName("body 中 private GETFIELD 只调用 canonical IncisionBridge")
    fun privateFieldUsesCanonicalAccessBridge() {
        val bytes = generate(
            buildSampleTargetBytes(),
            targetMethods = setOf("getValue" to "()I")
        )
        assertNotNull(bytes)
        val node = readNode(bytes!!)

        val accessInvokes = node.methods
            .flatMap { it.instructions.toArray().toList() }
            .filterIsInstance<MethodInsnNode>()
            .filter { it.name == "accessFieldGet" }

        assertEquals(1, accessInvokes.size, "getValue 应产生一个字段访问 Bridge 调用")
        assertEquals("io/izzel/incision/bridge/IncisionBridge", accessInvokes.single().owner)
    }

    @Test
    @DisplayName("不加载 JVMTI 时 private 字段 body 可实际执行")
    fun bodyWithPrivateFieldAccessExecutesWithoutJvmti() {
        val targetBytes = buildSampleTargetBytes()
        val bodyBytes = generate(
            targetBytes,
            targetMethods = setOf("getValue" to "()I")
        )
        assertNotNull(bodyBytes)
        val loader = ByteClassLoader()
        val targetClass = loader.define(ownerInternal.replace('/', '.'), targetBytes)
        val bodyClass = loader.define(readNode(bodyBytes!!).name.replace('/', '.'), bodyBytes)
        val target = targetClass.getConstructor(Int::class.javaPrimitiveType).newInstance(37)

        val result = bodyClass.getMethod(getValueBody, Any::class.java, Array<Any>::class.java)
            .invoke(null, target, emptyArray<Any?>())

        assertEquals(37, result)
    }

    // ===== 行为基线：静态方法目标被忽略、空目标返回 null =====

    @Test
    @DisplayName("静态方法生成 body：无 self、参数从 slot 2 起映射，可实际执行")
    fun staticMethodTargetGeneratesExecutableBody() {
        val targetBytes = buildSampleTargetBytes()
        val bytes = generate(targetBytes, targetMethods = setOf("staticHelper" to "()I"))
        assertNotNull(bytes, "静态方法应生成 body，proceed() 才能调用原逻辑")
        val loader = ByteClassLoader()
        loader.define(ownerInternal.replace('/', '.'), targetBytes)
        val bodyClass = loader.define(readNode(bytes!!).name.replace('/', '.'), bytes)
        val body = bodyClass.getMethod(BodiesClassGenerator.bodyMethodName("staticHelper", "()I"), Any::class.java, Array<Any>::class.java)
        assertEquals(0, body.invoke(null, null, emptyArray<Any?>()))
    }

    // ===== 宿主 private 方法调用 / super 调用 =====

    class PrivateCallFixture(private var base: Int) {
        var calls = 0
        private fun bump(step: Int): Int { calls += step; return calls }
        private fun label(prefix: String, n: Long, flag: Boolean): String = "$prefix:$n:$flag:$base"
        private fun fail(): Nothing = throw java.io.IOException("checked-$base")
        fun measure(s: String): Int { bump(2); return base + s.length }
        fun describe(n: Long): String = label("d", n * 2, n > 0)
        fun explode(): Int { if (base > 0) fail(); return 0 }
        companion object {
            @JvmStatic private fun twice(x: Int) = x * 2
            @JvmStatic fun staticCalc(x: Int, y: Long): Long = twice(x) + y
        }
    }

    private fun fixtureBytes(cls: Class<*>): ByteArray =
        cls.getResourceAsStream("/" + cls.name.replace('.', '/') + ".class")!!.use { it.readBytes() }

    private fun bodyOf(cls: Class<*>, name: String, desc: String): java.lang.reflect.Method {
        val owner = cls.name.replace('.', '/')
        val bytes = BodiesClassGenerator.generate(fixtureBytes(cls), owner, setOf(name to desc), owner + "\$\$IncisionBodies\$" + name)
        assertNotNull(bytes, "$name$desc 应生成 body")
        // 伴生类定义在宿主所在 loader 的子 loader 中，可解析宿主类型但不是 nestmate，与运行期一致。
        val bodyClass = ByteClassLoader().define(readNode(bytes!!).name.replace('/', '.'), bytes)
        return bodyClass.getMethod(BodiesClassGenerator.bodyMethodName(name, desc), Any::class.java, Array<Any>::class.java)
    }

    @Test
    @DisplayName("调用宿主 private 方法的 body 经 Bridge 反射转发，可实际执行且副作用正确")
    fun privateMethodCallIsForwardedThroughBridge() {
        val fx = PrivateCallFixture(100)
        val measure = bodyOf(PrivateCallFixture::class.java, "measure", "(Ljava/lang/String;)I")
        assertEquals(103, measure.invoke(null, fx, arrayOf<Any?>("abc")))
        assertEquals(2, fx.calls, "private bump(int) 的副作用必须生效")

        val describe = bodyOf(PrivateCallFixture::class.java, "describe", "(J)Ljava/lang/String;")
        assertEquals("d:10:true:100", describe.invoke(null, fx, arrayOf<Any?>(5L)), "long/boolean/引用混合参数")

        val bytes = BodiesClassGenerator.generate(
            fixtureBytes(PrivateCallFixture::class.java), Type.getInternalName(PrivateCallFixture::class.java),
            setOf("measure" to "(Ljava/lang/String;)I"),
        )!!
        val calls = readNode(bytes).methods.flatMap { it.instructions.toArray().toList() }.filterIsInstance<MethodInsnNode>()
        assertTrue(calls.any { it.owner == "io/izzel/incision/bridge/IncisionBridge" && it.name == BodiesClassGenerator.ACCESS_INVOKE })
        assertFalse(calls.any { it.opcode == INVOKESPECIAL && it.name == "bump" }, "不得保留对 private 方法的直接 INVOKESPECIAL")
    }

    @Test
    @DisplayName("private 方法抛出的受检异常原样透传，不被包装")
    fun privateMethodExceptionIsPropagatedUnwrapped() {
        val explode = bodyOf(PrivateCallFixture::class.java, "explode", "()I")
        val thrown = runCatching { explode.invoke(null, PrivateCallFixture(7), emptyArray<Any?>()) }.exceptionOrNull()
        val cause = (thrown as? java.lang.reflect.InvocationTargetException)?.targetException
        assertTrue(cause is java.io.IOException, "应透传原始 IOException，实际: $cause")
        assertEquals("checked-7", cause!!.message)
    }

    @Test
    @DisplayName("静态方法调用 private static 方法可执行")
    fun staticBodyCallingPrivateStatic() {
        val body = bodyOf(PrivateCallFixture::class.java, "staticCalc", "(IJ)J")
        assertEquals(2L * 4 + 5, body.invoke(null, null, arrayOf<Any?>(4, 5L)))
    }

    @Test
    @DisplayName("旧版 Bridge 不支持 accessInvoke 时，含 private 调用的 body 跳过生成")
    fun privateCallSkippedWhenBridgeLacksAccessInvoke() {
        val bytes = BodiesClassGenerator.generate(
            fixtureBytes(PrivateCallFixture::class.java), Type.getInternalName(PrivateCallFixture::class.java),
            setOf("measure" to "(Ljava/lang/String;)I"), privateInvokeSupported = false,
        )
        assertNull(bytes)
    }

    open class SuperBase { open fun value(): Int = 1 }
    class SuperChild : SuperBase() { override fun value(): Int = super.value() + 1 }

    @Test
    @DisplayName("super 调用无法在 side-car 中还原，仍跳过生成")
    fun superCallStillSkipped() {
        val bytes = BodiesClassGenerator.generate(
            fixtureBytes(SuperChild::class.java), Type.getInternalName(SuperChild::class.java), setOf("value" to "()I"),
        )
        assertNull(bytes)
    }

    @Test
    @DisplayName("空目标集合返回 null")
    fun emptyTargetsReturnsNull() {
        val bytes = generate(buildSampleTargetBytes(), targetMethods = emptySet())
        assertNull(bytes)
    }

    @Test
    @DisplayName("普通实例方法正常生成 body 且类名为 owner\$\$IncisionBodies")
    fun normalMethodGeneratesBody() {
        val bytes = generate(
            buildSampleTargetBytes(),
            targetMethods = setOf("getValue" to "()I")
        )
        assertNotNull(bytes)
        val node = readNode(bytes!!)
        assertTrue(
            node.name.endsWith("\$\$IncisionBodies"),
            "bodies 类名应以 \$\$IncisionBodies 结尾，实际: ${node.name}"
        )
        val body = node.methods.first { it.name == getValueBody }
        // 统一 body 描述符 (Object, Object[]) -> Object
        assertTrue(
            body.desc == "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
            "body 描述符应为统一签名，实际: ${body.desc}"
        )
        assertTrue(body.access and ACC_STATIC != 0, "body 方法应为 static")
    }

    // ===== Issue #740：同名重载必须生成互不冲突的 body 入口 =====

    private val overloadOwner = "taboolib/module/incision/weaver/sample/Overloads"

    /**
     * 构造：
     * - `public int intCalls; public int textCalls;`
     * - `measure(I)I`：intCalls++; return value * 3
     * - `measure(Ljava/lang/String;)Ljava/lang/String;`：textCalls++; return "<" + value + ">"
     */
    private fun buildOverloadBytes(): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        cw.visit(V1_8, ACC_PUBLIC, overloadOwner, null, "java/lang/Object", null)
        cw.visitField(ACC_PUBLIC, "intCalls", "I", null, null).visitEnd()
        cw.visitField(ACC_PUBLIC, "textCalls", "I", null, null).visitEnd()
        cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        cw.visitMethod(ACC_PUBLIC, "measure", "(I)I", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitInsn(DUP)
            visitFieldInsn(GETFIELD, overloadOwner, "intCalls", "I")
            visitInsn(ICONST_1)
            visitInsn(IADD)
            visitFieldInsn(PUTFIELD, overloadOwner, "intCalls", "I")
            visitVarInsn(ILOAD, 1)
            visitInsn(ICONST_3)
            visitInsn(IMUL)
            visitInsn(IRETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        cw.visitMethod(ACC_PUBLIC, "measure", "(Ljava/lang/String;)Ljava/lang/String;", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitInsn(DUP)
            visitFieldInsn(GETFIELD, overloadOwner, "textCalls", "I")
            visitInsn(ICONST_1)
            visitInsn(IADD)
            visitFieldInsn(PUTFIELD, overloadOwner, "textCalls", "I")
            visitLdcInsn("<")
            visitVarInsn(ALOAD, 1)
            visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "concat", "(Ljava/lang/String;)Ljava/lang/String;", false)
            visitLdcInsn(">")
            visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "concat", "(Ljava/lang/String;)Ljava/lang/String;", false)
            visitInsn(ARETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
    }

    @Test
    @DisplayName("同名重载生成两个可加载、可反射解析且互不干扰的 body 入口")
    fun overloadsProduceDistinctLoadableBodies() {
        val targetBytes = buildOverloadBytes()
        val intDesc = "(I)I"
        val textDesc = "(Ljava/lang/String;)Ljava/lang/String;"
        val bodyBytes = BodiesClassGenerator.generate(
            targetBytes, overloadOwner, setOf("measure" to intDesc, "measure" to textDesc)
        )
        assertNotNull(bodyBytes)
        val names = readNode(bodyBytes!!).methods.map { it.name }
        assertEquals(2, names.toSet().size, "两个重载的 body 方法名必须不同，实际: $names")

        val loader = ByteClassLoader()
        val targetClass = loader.define(overloadOwner.replace('/', '.'), targetBytes)
        val bodyClass = assertDoesNotThrow<Class<*>> {
            loader.define(readNode(bodyBytes).name.replace('/', '.'), bodyBytes)
        }
        val target = targetClass.getConstructor().newInstance()
        val intBody = bodyClass.getMethod(
            BodiesClassGenerator.bodyMethodName("measure", intDesc), Any::class.java, Array<Any>::class.java
        )
        val textBody = bodyClass.getMethod(
            BodiesClassGenerator.bodyMethodName("measure", textDesc), Any::class.java, Array<Any>::class.java
        )

        assertEquals(21, intBody.invoke(null, target, arrayOf<Any?>(7)))
        assertEquals(1, targetClass.getField("intCalls").getInt(target))
        assertEquals(0, targetClass.getField("textCalls").getInt(target))

        assertEquals("<replacement>", textBody.invoke(null, target, arrayOf<Any?>("replacement")))
        assertEquals(1, targetClass.getField("intCalls").getInt(target))
        assertEquals(1, targetClass.getField("textCalls").getInt(target))
    }

    @Test
    @DisplayName("bodyMethodName 对不同描述符一一对应且为合法 JVM 方法名")
    fun bodyMethodNameIsInjectiveAndLegal() {
        val descs = listOf(
            "(I)I", "(Ljava/lang/String;)Ljava/lang/String;", "([I)V", "([[Ljava/lang/Object;J)V",
            "(La_b/C;)V", "(La/b_C;)V", "(La_Sb;)V", "(La/b;)V",
        )
        val names = descs.map { BodiesClassGenerator.bodyMethodName("m", it) }
        assertEquals(descs.size, names.toSet().size, "编码必须可区分: $names")
        names.forEach { n ->
            assertFalse(n.any { it in ".;[/<>" }, "非法方法名字符: $n")
        }
    }

    @Test
    @DisplayName("loaderTag 对不同 loader 唯一、对同一 loader 稳定")
    fun loaderTagIsUniquePerLoader() {
        val loaders = (0 until 2000).map { object : ClassLoader(null) {} }
        val tags = loaders.map { BridgeClassLoader.loaderTag(it) }
        assertEquals(loaders.size, tags.toSet().size)
        assertEquals(tags[0], BridgeClassLoader.loaderTag(loaders[0]))
    }

    @Test
    @DisplayName("内容摘要：方法体不变则相同，改变则不同；不受同类其他方法影响")
    fun contentDigestTracksOnlyTargetMethod() {
        val base = buildSampleTargetBytes()
        val d1 = BodiesClassGenerator.contentDigest(base, ownerInternal, "getValue", "()I")
        assertEquals(d1, BodiesClassGenerator.contentDigest(buildSampleTargetBytes(), ownerInternal, "getValue", "()I"))
        // 修改另一个方法（staticHelper）不影响 getValue 的摘要
        val node = readNode(base)
        node.methods.first { it.name == "staticHelper" }.instructions.insert(org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.NOP))
        val changedOther = ClassWriter(0).also { node.accept(it) }.toByteArray()
        assertEquals(d1, BodiesClassGenerator.contentDigest(changedOther, ownerInternal, "getValue", "()I"))
        // 修改目标方法则摘要变化
        val node2 = readNode(base)
        node2.methods.first { it.name == "getValue" }.instructions.insert(org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.NOP))
        val changedSelf = ClassWriter(0).also { node2.accept(it) }.toByteArray()
        assertFalse(d1 == BodiesClassGenerator.contentDigest(changedSelf, ownerInternal, "getValue", "()I"))
    }

    // ===== 工具 =====

    private fun generate(originalBytes: ByteArray, targetMethods: Set<Pair<String, String>>): ByteArray? {
        return BodiesClassGenerator.generate(originalBytes, ownerInternal, targetMethods)
    }
}

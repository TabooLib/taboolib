package taboolib.module.incision.weaver

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.IincInsnNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TryCatchBlockNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import taboolib.module.incision.diagnostic.Forensics

/**
 * Side-car bodies 类生成器。
 *
 * 对于目标类 `Foo`，当其方法被 SPLICE 织入（原方法体被 wrapper 替换）后，
 * 本生成器将原方法体的指令流复制到一个同包伴生类 `Foo$$IncisionBodies` 的
 * static 方法中，签名统一为：
 *
 * ```
 * static Object <name>$body$<编码后的原描述符>(Object self, Object[] args)
 * ```
 *
 * 方法名必须包含完整原始描述符：所有 body 方法共用同一个包装描述符，若只用原方法名，
 * 同名重载会在伴生类中占用相同的 JVM 方法坐标，defineClass 抛 `Duplicate method name`。
 * 生成端与 [taboolib.module.incision.runtime.TheatreDispatcher] 查找端统一使用 [bodyMethodName]。
 *
 * 这样 [taboolib.module.incision.runtime] 的 `proceed()` / `proceedResult()`
 * 可以通过反射调用 bodies 方法，获取原方法逻辑的执行结果。
 *
 * 实现要点：
 * - 接收**织入前**的原始字节码，复制指令流安全无递归
 * - slot 0/1 保留给 self/args 入参；slot 2 保存 CAST 后的 `_self`；
 *   slot 3.. 保存拆箱后的参数；原方法指令中所有 local slot 统一偏移 +2
 * - 返回指令全部替换为装箱 + ARETURN
 * - try-catch 表通过 label map 一并映射
 * - COMPUTE_FRAMES 自动重算栈帧，不处理原 FrameNode
 */
object BodiesClassGenerator {

    const val BODIES_SUFFIX = "\$\$IncisionBodies"
    const val BODY_METHOD_SUFFIX = "\$body"

    /**
     * 计算原方法对应的 body 方法名：`<name>$body$<escaped desc>`。
     *
     * 描述符中 `/` `;` `[` 不能出现在 JVM 方法名中，这里使用以 `_` 为转义前缀的可逆编码
     * （`_` 本身也被转义），保证不同描述符一一对应，不依赖截断哈希。
     */
    @JvmStatic
    fun bodyMethodName(name: String, descriptor: String): String {
        val sb = StringBuilder(name.length + descriptor.length + 16)
        sb.append(name).append(BODY_METHOD_SUFFIX).append('$')
        for (c in descriptor) {
            when (c) {
                '_' -> sb.append("_U")
                '/' -> sb.append("_S")
                ';' -> sb.append("_E")
                '[' -> sb.append("_A")
                '(' -> sb.append("_L")
                ')' -> sb.append("_R")
                '.' -> sb.append("_D")
                '<' -> sb.append("_O")
                '>' -> sb.append("_C")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /**
     * 生成规则版本；改变 body 生成逻辑时递增，使内容寻址的旧伴生类不被误复用。
     * 2：支持 static 目标与本类 private 方法调用（经 canonical Bridge 反射转发）。
     */
    private const val FORMAT_VERSION = 2

    /**
     * 计算单个方法 body 的内容摘要（十六进制，32 位）。
     *
     * 6.5 共享运行时下伴生类按内容寻址：摘要相同即生成结果相同，可在多个插件、多次安装之间复用同一个类。
     * 输入覆盖所有影响生成结果的因素：owner、class 版本、方法访问标志 / 名称 / 描述符 / 指令流（含 Site 织入结果）
     * 及 try-catch、owner 的 private 字段表、生成规则版本。不含栈帧（生成时按 COMPUTE_FRAMES 重算）。
     *
     * @return 摘要；方法不存在时返回 null
     */
    @JvmStatic
    fun contentDigest(originalBytes: ByteArray, ownerInternalName: String, name: String, descriptor: String): String? =
        parseForDigest(originalBytes).let { contentDigest(it, ownerInternalName, name, descriptor) }

    /** 解析一次供多个方法计算摘要；不展开栈帧，摘要只依赖指令与结构。 */
    @JvmStatic
    fun parseForDigest(originalBytes: ByteArray): ClassNode =
        ClassNode().also { ClassReader(originalBytes).accept(it, ClassReader.SKIP_FRAMES) }

    /** 解析一次供多个方法生成 body；生成过程只读取该节点，可安全复用。 */
    @JvmStatic
    fun parseForGenerate(originalBytes: ByteArray): ClassNode =
        ClassNode().also { ClassReader(originalBytes).accept(it, ClassReader.EXPAND_FRAMES) }

    /** 在已解析节点（[parseForDigest]）上计算单个方法的内容摘要。 */
    @JvmStatic
    fun contentDigest(node: ClassNode, ownerInternalName: String, name: String, descriptor: String): String? {
        val method = node.methods.firstOrNull { it.name == name && it.desc == descriptor } ?: return null
        val probe = ClassNode().also {
            it.version = node.version
            it.access = node.access
            it.name = ownerInternalName
            it.superName = node.superName
            it.fields = node.fields
                ?.filter { f -> f.access and ACC_PRIVATE != 0 }
                ?.sortedBy { f -> f.name + f.desc }
                ?.toMutableList()
            it.methods = mutableListOf(method)
        }
        val writer = ClassWriter(0)
        probe.accept(writer)
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update(FORMAT_VERSION.toByte())
        md.update(writer.toByteArray())
        return md.digest().take(16).joinToString("") { "%02x".format(it) }
    }

    /** 统一的 body 方法描述符 */
    const val BODY_DESC = "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"

    /**
     * 生成 side-car bodies 类。
     *
     * @param originalBytes 目标类的原始字节码（织入前）
     * @param ownerInternalName 目标类 JVM 内部名，如 "com/example/Foo"
     * @param bodiesInternalName 伴生类内部名，默认 `owner$$IncisionBodies`
     * @param targetMethods 需要生成 body 的方法集合，元素为 (name, descriptor)
     * @param privateInvokeSupported canonical Bridge 是否提供 [ACCESS_INVOKE]；旧版本 Bridge 先注入时为 false，
     *        含本类 private 方法调用的 body 跳过生成，避免运行期 NoSuchMethodError
     * @return bodies 类字节码；若无任何方法可生成则返回 null
     */
    fun generate(
        originalBytes: ByteArray,
        ownerInternalName: String,
        targetMethods: Set<Pair<String, String>>,
        bodiesInternalName: String = ownerInternalName + BODIES_SUFFIX,
        privateInvokeSupported: Boolean = true,
    ): ByteArray? {
        if (targetMethods.isEmpty()) return null
        return generate(parseForGenerate(originalBytes), ownerInternalName, targetMethods, bodiesInternalName, privateInvokeSupported)
    }

    /**
     * 在已解析节点（[parseForGenerate]）上生成 side-car bodies 类。
     * 只读取 [originalNode]，同一节点可用于多次生成。
     */
    fun generate(
        originalNode: ClassNode,
        ownerInternalName: String,
        targetMethods: Set<Pair<String, String>>,
        bodiesInternalName: String = ownerInternalName + BODIES_SUFFIX,
        privateInvokeSupported: Boolean = true,
    ): ByteArray? {
        if (targetMethods.isEmpty()) return null

        // 构造 bodies 类
        val bodiesNode = ClassNode()
        bodiesNode.version = originalNode.version
        bodiesNode.access = ACC_PUBLIC or ACC_SYNTHETIC
        bodiesNode.name = bodiesInternalName
        bodiesNode.superName = "java/lang/Object"

        // 收集 private 字段 → 用于将 GETFIELD/PUTFIELD 替换为 getter/setter
        val privateFields = originalNode.fields
            ?.filter { it.access and ACC_PRIVATE != 0 }
            ?.associate { it.name to it.desc }
            ?: emptyMap()
        // 本类 private 方法：side-car 不是宿主 nestmate，任何 opcode 直接调用都会 IllegalAccessError / VerifyError，
        // 改写为 canonical Bridge 反射调用。
        val privateMethods = originalNode.methods
            .filter { it.access and ACC_PRIVATE != 0 && it.name != "<init>" && it.name != "<clinit>" }
            .map { it.name + it.desc }
            .toSet()
        val access = OwnerAccess(ownerInternalName, privateFields, privateMethods, privateInvokeSupported)

        var generated = 0
        for (method in originalNode.methods) {
            val key = method.name to method.desc
            if (key !in targetMethods) continue
            if (method.access and ACC_ABSTRACT != 0) continue
            if (method.access and ACC_NATIVE != 0) continue

            val bodyMethod = generateBodyMethod(method, access)
            if (bodyMethod != null) {
                bodiesNode.methods.add(bodyMethod)
                generated++
            }
        }

        if (generated == 0) return null

        val writer = object : ClassWriter(COMPUTE_MAXS or COMPUTE_FRAMES) {
            override fun getCommonSuperClass(type1: String, type2: String): String {
                // 保守但安全：frame 校验对象类型时统一退化到 Object
                return "java/lang/Object"
            }
        }
        bodiesNode.accept(writer)
        return writer.toByteArray()
    }

    // ─────────────────────────────────────────────────────────────────

    /** 生成 body 时需要改写的宿主私有成员。 */
    private class OwnerAccess(
        val ownerInternal: String,
        val privateFields: Map<String, String>,
        /** `name + desc` */
        val privateMethods: Set<String>,
        val privateInvokeSupported: Boolean,
    ) {
        fun isPrivateMethodCall(insn: MethodInsnNode): Boolean =
            insn.owner == ownerInternal && (insn.name + insn.desc) in privateMethods
    }

    private fun generateBodyMethod(original: MethodNode, access: OwnerAccess): MethodNode? {
        val ownerInternal = access.ownerInternal
        val isStatic = original.access and ACC_STATIC != 0

        // 跳过构造函数 / 静态初始化块：
        // 1. JVM 方法名规范禁止普通方法名包含 '<' '>'，"<init>$body" / "<clinit>$body" 属非法方法名，
        //    直接生成会触发 ClassFormatError: Illegal method name。
        // 2. 构造函数体通常包含对 super()/this() 的 INVOKESPECIAL，无法在 static body 上下文中安全复制。
        // 这类目标由 Incision 运行期回退到 IncisionBridge.dispatch 反射分发处理，无需 side-car body。
        if (original.name == "<init>" || original.name == "<clinit>") {
            Forensics.debug(
                "BodiesClassGenerator: 跳过 ${ownerInternal}.${original.name}${original.desc} " +
                    "(构造/静态初始化方法不生成 side-car body)"
            )
            return null
        }

        val argTypes = Type.getArgumentTypes(original.desc)
        val returnType = Type.getReturnType(original.desc)

        val body = MethodNode(
            ACC_PUBLIC or ACC_STATIC,
            bodyMethodName(original.name, original.desc),
            BODY_DESC,
            null,
            original.exceptions?.toTypedArray()
        )

        // 预检：side-car 不是目标类的子类。本类 private 方法调用可改写为 Bridge 反射；其余非构造 INVOKESPECIAL
        // （super.xxx() / 接口 default 的 super 调用）无法用反射还原非虚分派语义，必须拒绝生成而不是留到调用时报 VerifyError。
        unsupportedInvokeReason(original, access)?.let { reason ->
            Forensics.debug("BodiesClassGenerator: 跳过 ${ownerInternal}.${original.name}${original.desc} ($reason)")
            return null
        }

        val insns = body.instructions

        // Prologue: (Object self, Object[] args) → _self + 拆箱后的参数
        // 实例方法：slot 0 = self, slot 1 = args, slot 2 = _self(owner), slot 3.. = unboxed args
        // 静态方法：slot 0 = self(恒为 null), slot 1 = args, slot 2.. = unboxed args
        // 两种情况下原方法 local n 都映射到 n + 2。
        var nextSlot = 2
        if (!isStatic) {
            insns.add(VarInsnNode(ALOAD, 0))
            insns.add(TypeInsnNode(CHECKCAST, ownerInternal))
            insns.add(VarInsnNode(ASTORE, 2))
            nextSlot = 3
        }
        for ((i, argType) in argTypes.withIndex()) {
            insns.add(VarInsnNode(ALOAD, 1))
            insns.add(pushInt(i))
            insns.add(InsnNode(AALOAD))
            emitUnbox(insns, argType)
            insns.add(VarInsnNode(argType.getOpcode(ISTORE), nextSlot))
            nextSlot += argType.size
        }

        // 复制原方法指令流（slot +2、return 装箱替换、label 映射）
        val labelMap = HashMap<LabelNode, LabelNode>()
        for (insn in original.instructions) {
            if (insn is LabelNode) labelMap[insn] = LabelNode()
        }

        // private 方法改写需要暂存实参的临时 slot：位于所有映射后的原 local 之后。
        val scratchBase = original.maxLocals + 2
        cloneInstructionsInto(insns, original, returnType, labelMap, access, scratchBase)

        // try-catch 表映射
        for (tcb in original.tryCatchBlocks) {
            val start = labelMap[tcb.start] ?: continue
            val end = labelMap[tcb.end] ?: continue
            val handler = labelMap[tcb.handler] ?: continue
            body.tryCatchBlocks.add(TryCatchBlockNode(start, end, handler, tcb.type))
        }

        // COMPUTE_MAXS / COMPUTE_FRAMES 会重算
        body.maxStack = 0
        body.maxLocals = 0

        return body
    }

    private fun unsupportedInvokeReason(original: MethodNode, access: OwnerAccess): String? {
        for (insn in original.instructions) {
            if (insn !is MethodInsnNode) continue
            if (access.isPrivateMethodCall(insn)) {
                if (!access.privateInvokeSupported) return "调用本类 private 方法，但当前 canonical Bridge 不支持 $ACCESS_INVOKE"
                continue
            }
            if (insn.opcode == INVOKESPECIAL && insn.name != "<init>") return "包含 super/default 的 INVOKESPECIAL，side-car 无法还原非虚分派"
        }
        return null
    }

    /**
     * canonical Bridge 固定存在于 bootstrap/system ClassLoader，服务端类与第三方插件类均可解析。
     * Side-car body 不能调用插件私有副本中的 JVMTI native：多插件各有独立 ClassLoader，而同一
     * native image 在 JVM 中只能由一个 loader 绑定，后续插件会得到 UnsatisfiedLinkError。
     */
    private const val ACCESS_BRIDGE = "io/izzel/incision/bridge/IncisionBridge"

    /** canonical Bridge 上转发本类 private 方法调用的入口名。 */
    const val ACCESS_INVOKE = "accessInvoke"
    private const val ACCESS_INVOKE_DESC =
        "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;"

    /**
     * 克隆原方法指令流到 [out]，做 slot 偏移、return 替换、private 字段访问替换。
     *
     * 规则：
     * - [VarInsnNode].var 与 [IincInsnNode].var：+2
     * - xRETURN（基本类型）：装箱 + ARETURN
     * - RETURN（void）：ACONST_NULL + ARETURN
     * - ARETURN：保持
     * - GETFIELD/PUTFIELD 访问 private 字段：替换为 canonical Bridge 的反射访问入口
     * - 调用本类 private 方法：替换为 canonical Bridge 的 [ACCESS_INVOKE]
     */
    private fun cloneInstructionsInto(
        out: InsnList,
        original: MethodNode,
        returnType: Type,
        labelMap: HashMap<LabelNode, LabelNode>,
        access: OwnerAccess,
        scratchBase: Int,
    ) {
        val ownerInternal = access.ownerInternal
        val privateFields = access.privateFields
        for (insn in original.instructions) {
            val cloned: AbstractInsnNode = insn.clone(labelMap)

            if (cloned is MethodInsnNode && access.isPrivateMethodCall(cloned)) {
                emitPrivateInvoke(out, cloned, ownerInternal, scratchBase)
                continue
            }

            when (cloned) {
                is VarInsnNode -> cloned.`var` += 2
                is IincInsnNode -> cloned.`var` += 2
            }

            // private 字段访问 → 通过系统级 Bridge 解析，避免 side-car 不具备宿主 nestmate 权限。
            if (cloned is FieldInsnNode && cloned.owner == ownerInternal && cloned.name in privateFields) {
                when (cloned.opcode) {
                    GETFIELD -> {
                        // 栈顶: objectref → 需要: objectref, ownerClass, fieldName, fieldDesc → Object
                        // 获取 owner 的 Class 对象
                        out.add(LdcInsnNode(Type.getObjectType(ownerInternal)))
                        out.add(LdcInsnNode(cloned.name))
                        out.add(LdcInsnNode(cloned.desc))
                        out.add(MethodInsnNode(
                            INVOKESTATIC, ACCESS_BRIDGE, "accessFieldGet",
                            "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;",
                            false
                        ))
                        // 返回的是 Object（已装箱），需要拆箱回原始类型
                        val fieldType = Type.getType(cloned.desc)
                        emitUnbox(out, fieldType)
                        continue
                    }
                    PUTFIELD -> {
                        // 栈顶: objectref, value → 需要: objectref, ownerClass, fieldName, fieldDesc, value(boxed)
                        // 先装箱 value
                        val fieldType = Type.getType(cloned.desc)
                        emitBox(out, fieldType)
                        // 栈: objectref, boxedValue
                        // 需要重新排列为: objectref, ownerClass, fieldName, fieldDesc, boxedValue
                        // 用临时变量暂存 boxedValue
                        out.add(VarInsnNode(ASTORE, 0)) // 暂存到 slot 0（self 参数，此时已不需要）
                        // 栈: objectref
                        out.add(LdcInsnNode(Type.getObjectType(ownerInternal)))
                        out.add(LdcInsnNode(cloned.name))
                        out.add(LdcInsnNode(cloned.desc))
                        out.add(VarInsnNode(ALOAD, 0)) // 取回 boxedValue
                        out.add(MethodInsnNode(
                            INVOKESTATIC, ACCESS_BRIDGE, "accessFieldSet",
                            "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V",
                            false
                        ))
                        continue
                    }
                    GETSTATIC -> {
                        // 无栈顶对象，直接调用 nStaticFieldGet
                        out.add(LdcInsnNode(Type.getObjectType(ownerInternal)))
                        out.add(LdcInsnNode(cloned.name))
                        out.add(LdcInsnNode(cloned.desc))
                        out.add(MethodInsnNode(
                            INVOKESTATIC, ACCESS_BRIDGE, "accessStaticFieldGet",
                            "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;",
                            false
                        ))
                        val fieldType = Type.getType(cloned.desc)
                        emitUnbox(out, fieldType)
                        continue
                    }
                    PUTSTATIC -> {
                        // 栈顶: value → 需要: ownerClass, fieldName, fieldDesc, value(boxed)
                        val fieldType = Type.getType(cloned.desc)
                        emitBox(out, fieldType)
                        out.add(VarInsnNode(ASTORE, 0))
                        out.add(LdcInsnNode(Type.getObjectType(ownerInternal)))
                        out.add(LdcInsnNode(cloned.name))
                        out.add(LdcInsnNode(cloned.desc))
                        out.add(VarInsnNode(ALOAD, 0))
                        out.add(MethodInsnNode(
                            INVOKESTATIC, ACCESS_BRIDGE, "accessStaticFieldSet",
                            "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V",
                            false
                        ))
                        continue
                    }
                }
            }

            if (cloned is InsnNode) {
                when (cloned.opcode) {
                    IRETURN, LRETURN, FRETURN, DRETURN -> {
                        emitBox(out, returnType)
                        out.add(InsnNode(ARETURN))
                        continue
                    }
                    RETURN -> {
                        out.add(InsnNode(ACONST_NULL))
                        out.add(InsnNode(ARETURN))
                        continue
                    }
                    ARETURN -> {
                        out.add(cloned)
                        continue
                    }
                }
            }

            out.add(cloned)
        }
    }

    /**
     * 把 `[receiver,] a1..an → ret` 改写为
     * `IncisionBridge.accessInvoke(receiver|null, Owner.class, name, desc, new Object[]{a1..an})` 并按返回类型拆箱。
     * 实参先逆序存入临时 slot 再装箱入数组；Bridge 透传原方法抛出的异常，保持异常语义不变。
     */
    private fun emitPrivateInvoke(out: InsnList, call: MethodInsnNode, ownerInternal: String, scratchBase: Int) {
        val argTypes = Type.getArgumentTypes(call.desc)
        val slots = IntArray(argTypes.size)
        var next = scratchBase
        for (i in argTypes.indices) {
            slots[i] = next
            next += argTypes[i].size
        }
        for (i in argTypes.indices.reversed()) {
            out.add(VarInsnNode(argTypes[i].getOpcode(ISTORE), slots[i]))
        }
        if (call.opcode == INVOKESTATIC) out.add(InsnNode(ACONST_NULL))
        out.add(LdcInsnNode(Type.getObjectType(ownerInternal)))
        out.add(LdcInsnNode(call.name))
        out.add(LdcInsnNode(call.desc))
        out.add(pushInt(argTypes.size))
        out.add(TypeInsnNode(ANEWARRAY, "java/lang/Object"))
        for (i in argTypes.indices) {
            out.add(InsnNode(DUP))
            out.add(pushInt(i))
            out.add(VarInsnNode(argTypes[i].getOpcode(ILOAD), slots[i]))
            emitBox(out, argTypes[i])
            out.add(InsnNode(AASTORE))
        }
        out.add(MethodInsnNode(INVOKESTATIC, ACCESS_BRIDGE, ACCESS_INVOKE, ACCESS_INVOKE_DESC, false))
        val ret = Type.getReturnType(call.desc)
        if (ret.sort == Type.VOID) out.add(InsnNode(POP)) else emitUnbox(out, ret)
    }

    // ─────────────────────────────────────────────────────────────────
    // 装箱 / 拆箱 / int 常量

    /**
     * 栈顶是 Object（args[i]），按 [target] 类型拆箱为对应原始值或引用。
     */
    private fun emitUnbox(out: InsnList, target: Type) {
        when (target.sort) {
            Type.BOOLEAN -> {
                out.add(TypeInsnNode(CHECKCAST, "java/lang/Boolean"))
                out.add(MethodInsnNode(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false))
            }
            Type.BYTE -> {
                out.add(TypeInsnNode(CHECKCAST, "java/lang/Byte"))
                out.add(MethodInsnNode(INVOKEVIRTUAL, "java/lang/Byte", "byteValue", "()B", false))
            }
            Type.CHAR -> {
                out.add(TypeInsnNode(CHECKCAST, "java/lang/Character"))
                out.add(MethodInsnNode(INVOKEVIRTUAL, "java/lang/Character", "charValue", "()C", false))
            }
            Type.SHORT -> {
                out.add(TypeInsnNode(CHECKCAST, "java/lang/Short"))
                out.add(MethodInsnNode(INVOKEVIRTUAL, "java/lang/Short", "shortValue", "()S", false))
            }
            Type.INT -> {
                out.add(TypeInsnNode(CHECKCAST, "java/lang/Integer"))
                out.add(MethodInsnNode(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false))
            }
            Type.LONG -> {
                out.add(TypeInsnNode(CHECKCAST, "java/lang/Long"))
                out.add(MethodInsnNode(INVOKEVIRTUAL, "java/lang/Long", "longValue", "()J", false))
            }
            Type.FLOAT -> {
                out.add(TypeInsnNode(CHECKCAST, "java/lang/Float"))
                out.add(MethodInsnNode(INVOKEVIRTUAL, "java/lang/Float", "floatValue", "()F", false))
            }
            Type.DOUBLE -> {
                out.add(TypeInsnNode(CHECKCAST, "java/lang/Double"))
                out.add(MethodInsnNode(INVOKEVIRTUAL, "java/lang/Double", "doubleValue", "()D", false))
            }
            Type.OBJECT, Type.ARRAY -> {
                out.add(TypeInsnNode(CHECKCAST, target.internalName))
            }
            else -> error("unsupported type sort: ${target.sort}")
        }
    }

    /**
     * 栈顶是原始类型/引用值，装箱为 Object。
     */
    private fun emitBox(out: InsnList, source: Type) {
        when (source.sort) {
            Type.BOOLEAN -> out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false))
            Type.BYTE -> out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;", false))
            Type.CHAR -> out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Character", "valueOf", "(C)Ljava/lang/Character;", false))
            Type.SHORT -> out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Short", "valueOf", "(S)Ljava/lang/Short;", false))
            Type.INT -> out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false))
            Type.LONG -> out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false))
            Type.FLOAT -> out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false))
            Type.DOUBLE -> out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false))
            Type.OBJECT, Type.ARRAY -> { /* 已是引用，无需装箱 */ }
            Type.VOID -> error("emitBox called with VOID")
            else -> error("unsupported type sort: ${source.sort}")
        }
    }

    /**
     * 产出把 int 常量压栈的最短指令。
     */
    private fun pushInt(value: Int): AbstractInsnNode {
        return when {
            value == -1 -> InsnNode(ICONST_M1)
            value == 0 -> InsnNode(ICONST_0)
            value == 1 -> InsnNode(ICONST_1)
            value == 2 -> InsnNode(ICONST_2)
            value == 3 -> InsnNode(ICONST_3)
            value == 4 -> InsnNode(ICONST_4)
            value == 5 -> InsnNode(ICONST_5)
            value in Byte.MIN_VALUE..Byte.MAX_VALUE -> IntInsnNode(BIPUSH, value)
            value in Short.MIN_VALUE..Short.MAX_VALUE -> IntInsnNode(SIPUSH, value)
            else -> LdcInsnNode(value)
        }
    }
}

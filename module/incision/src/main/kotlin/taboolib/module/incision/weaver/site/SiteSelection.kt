package taboolib.module.incision.weaver.site

import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.analysis.Analyzer
import org.objectweb.asm.tree.analysis.BasicInterpreter
import org.objectweb.asm.tree.analysis.BasicValue
import taboolib.module.incision.annotation.MatchMode
import taboolib.module.incision.annotation.MatchGroup
import taboolib.module.incision.api.Anchor
import taboolib.module.incision.api.Shift
import taboolib.module.incision.remap.RemapRouter

internal data class LocalSlot(
    val slot: Int, val type: Type, val ordinal: Int = -1, val name: String = "", val writable: Boolean = false,
) {
    init {
        require(slot >= -1 && ordinal >= -1 && listOf(slot >= 0, ordinal >= 0, name.isNotEmpty()).count { it } <= 1) {
            "@Local slot、ordinal、name 只能指定其一"
        }
        require(type.sort in Type.BOOLEAN..Type.OBJECT) { "Invalid local type $type" }
    }
}

internal data class SiteSelection(
    val bounds: Pair<SiteSpec, SiteSpec>?,
    val locals: List<LocalSlot>,
    val group: MatchGroup? = null,
    val constant: Any? = null,
)

/** 边界只在原始指令中求值，普通 Site 的 ordinal 必须在过滤后计数。 */
internal fun SiteSpec.sliceRange(nodes: Array<AbstractInsnNode>): IntRange {
    val (from, to) = requireNotNull(selection?.bounds)
    fun boundary(raw: SiteSpec, start: Boolean): Int {
        require(raw.ordinal >= 0 && raw.offset == 0 && raw.shift == Shift.BEFORE &&
            raw.minMatches == 1 && raw.maxMatches == 1) { "@Slice 边界只支持单一 ordinal 和默认偏移：$adviceId" }
        if (raw.anchor == Anchor.HEAD || raw.anchor == Anchor.TAIL) {
            require(raw.ordinal == 0 && start == (raw.anchor == Anchor.HEAD)) {
                "@Slice 仅允许 HEAD 作为起点、TAIL 作为终点，ordinal 必须为 0: $adviceId"
            }
            return if (start) -1 else nodes.size
        }
        val bound = raw.remapBoundary()
        return nodes.indices.asSequence().filter { bound.accepts(nodes[it]) }.drop(bound.ordinal).firstOrNull()
            ?: error("@Slice 边界未命中: $adviceId ${raw.anchor} ${raw.namePattern} ordinal=${raw.ordinal}")
    }
    val start = boundary(from, true)
    val end = boundary(to, false)
    require(start < end) { "@Slice 边界顺序错误: $adviceId $start..$end" }
    return (start + 1) until end
}

private fun SiteSpec.remapBoundary(): SiteSpec {
    if (ownerPattern.isBlank() || matchMode == MatchMode.GLOB) {
        return copy(descPattern = RemapRouter.resolveDescriptor(descPattern))
    }
    val (name, desc) = when (anchor) {
        Anchor.FIELD_GET, Anchor.FIELD_PUT -> RemapRouter.resolveField(ownerPattern, namePattern, descPattern)
        Anchor.INVOKE -> RemapRouter.resolveMethod(ownerPattern, namePattern, descPattern)
        else -> namePattern to descPattern
    }
    return copy(ownerPattern = RemapRouter.resolveOwner(ownerPattern), namePattern = name, descPattern = desc)
}

private fun SiteSpec.accepts(node: AbstractInsnNode): Boolean {
    fun member(owner: String, name: String, desc: String) = matchesPattern(ownerPattern, owner) &&
        matchesPattern(namePattern, name) && matchesPattern(descPattern, desc)
    return when (anchor) {
        Anchor.INVOKE -> node is MethodInsnNode && member(node.owner, node.name, node.desc)
        Anchor.FIELD_GET, Anchor.FIELD_PUT -> node is FieldInsnNode &&
            (anchor == Anchor.FIELD_GET) == (node.opcode == Opcodes.GETFIELD || node.opcode == Opcodes.GETSTATIC) &&
            member(node.owner, node.name, node.desc)
        Anchor.NEW -> node is TypeInsnNode && node.opcode == Opcodes.NEW && matchesPattern(ownerPattern, node.desc)
        Anchor.RETURN -> node.opcode in Opcodes.IRETURN..Opcodes.RETURN
        Anchor.THROW -> node.opcode == Opcodes.ATHROW
        else -> error("@Slice 仅允许 HEAD 作为起点、TAIL 作为终点")
    }
}

/** 每个方法至多分析一次。未初始化槽、宽值第二槽和不兼容的读指令必须在改写前拒绝。 */
internal class LocalFrames(private val method: MethodNode, owner: String) {
    private val interpreter = object : BasicInterpreter(Opcodes.ASM9) {
        override fun newValue(type: Type?): BasicValue? = when (type?.sort) {
            Type.OBJECT, Type.ARRAY -> BasicValue(type)
            else -> super.newValue(type)
        }

        override fun merge(a: BasicValue, b: BasicValue): BasicValue = when {
            a == b -> a
            a.isReference && b.isReference -> BasicValue.REFERENCE_VALUE
            else -> BasicValue.UNINITIALIZED_VALUE
        }
    }
    private val frames = Analyzer(interpreter).analyze(owner, method)

    fun resolve(site: SiteSpec, anchor: AbstractInsnNode): SiteSpec {
        require(method.name != "<init>" && site.offset == 0) { "@Local 不支持构造器或偏移: ${site.adviceId}" }
        require(site.shift != Shift.AFTER || (anchor.opcode !in Opcodes.IRETURN..Opcodes.RETURN && anchor.opcode != Opcodes.ATHROW)) {
            "@Local 不能在终止指令之后捕获: ${site.adviceId}"
        }
        // Site 只匹配调用/字段/NEW/终结指令，这些指令本身均不会写局部变量。
        val index = method.instructions.indexOf(anchor)
        val frame = requireNotNull(frames[index]) { "@Local 不可达: ${site.adviceId}" }
        val selection = requireNotNull(site.selection)
        val slots = selection.locals.map { request ->
            val expected = interpreter.newValue(request.type)
            val candidates = (0 until frame.locals).filter { slot ->
                if (request.slot >= 0 && slot != request.slot) return@filter false
                if (slot == 0 && method.access and Opcodes.ACC_STATIC == 0 && (request.writable || request.slot != 0)) return@filter false
                val value = frame.getLocal(slot)
                if (value == BasicValue.UNINITIALIZED_VALUE) return@filter false
                if (value != expected && !(value.isReference && expected?.isReference == true && !request.writable &&
                    (request.slot >= 0 || request.type.internalName == "java/lang/Object"))) return@filter false
                request.name.isEmpty() || method.localVariables.orEmpty().any { v ->
                    v.index == slot && v.name == request.name && v.desc == request.type.descriptor &&
                        index >= method.instructions.indexOf(v.start) && index < method.instructions.indexOf(v.end)
                }
            }
            val slot = if (request.ordinal < 0) candidates.singleOrNull() else candidates.getOrNull(request.ordinal)
            requireNotNull(slot) { "@Local 无唯一匹配: ${site.adviceId} $request candidates=$candidates" }
            request.copy(slot = slot, name = "", ordinal = -1)
        }
        val writable = slots.filter { it.writable }.map { it.slot }
        require(writable.size == writable.distinct().size) { "@Local 同一槽不能重复写入: ${site.adviceId}" }
        return site.copy().select(selection.copy(locals = slots))
    }
}

internal fun AbstractInsnNode.literal(): Any? = when (opcode) {
    in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> opcode - Opcodes.ICONST_0
    Opcodes.BIPUSH, Opcodes.SIPUSH -> (this as IntInsnNode).operand
    Opcodes.LCONST_0, Opcodes.LCONST_1 -> (opcode - Opcodes.LCONST_0).toLong()
    in Opcodes.FCONST_0..Opcodes.FCONST_2 -> (opcode - Opcodes.FCONST_0).toFloat()
    Opcodes.DCONST_0, Opcodes.DCONST_1 -> (opcode - Opcodes.DCONST_0).toDouble()
    Opcodes.LDC -> (this as LdcInsnNode).cst
    else -> null
}

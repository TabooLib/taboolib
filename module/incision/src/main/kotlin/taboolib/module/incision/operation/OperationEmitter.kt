package taboolib.module.incision.operation

import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.commons.GeneratorAdapter
import org.objectweb.asm.commons.Method
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import taboolib.module.incision.runtime.AdviceKind
import taboolib.module.incision.weaver.site.SiteSpec
import taboolib.module.incision.weaver.site.emitter.DispatcherEmitter

/** A reserved pre-allocation marker keeps SiteSpec's public JVM constructor unchanged. */
internal object OperationEmitter {
    const val OPERATION_SLOT = -2
    private val bridge = Type.getObjectType("io/izzel/incision/bridge/IncisionBridge")
    private val obj = Type.getType(Any::class.java)
    private val array = Type.getType("[Ljava/lang/Object;")
    private val dispatch = Method("dispatchBypass", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;")

    fun matches(site: SiteSpec) = site.kind == AdviceKind.BYPASS && site.bypassTempSlot == OPERATION_SLOT

    fun apply(host: MethodNode, anchor: AbstractInsnNode, site: SiteSpec): Boolean {
        if (!matches(site)) return false
        applyGroup(host, anchor, listOf(site))
        return true
    }

    fun applyGroup(host: MethodNode, anchor: AbstractInsnNode, sites: List<SiteSpec>) {
        val site = sites.first()
        require(sites.all(::matches))
        require(!host.name.startsWith('<')) { "Operation requires a non-constructor host" }
        val constructor = anchor is MethodInsnNode && anchor.name == "<init>"
        val tag = when (anchor.opcode) {
            Opcodes.INVOKESTATIC -> Opcodes.H_INVOKESTATIC
            Opcodes.INVOKEVIRTUAL -> Opcodes.H_INVOKEVIRTUAL
            Opcodes.INVOKEINTERFACE -> Opcodes.H_INVOKEINTERFACE
            Opcodes.GETSTATIC -> Opcodes.H_GETSTATIC
            Opcodes.PUTSTATIC -> Opcodes.H_PUTSTATIC
            Opcodes.GETFIELD -> Opcodes.H_GETFIELD
            Opcodes.PUTFIELD -> Opcodes.H_PUTFIELD
            Opcodes.INVOKESPECIAL -> {
                require(constructor) { "Only constructor INVOKESPECIAL is supported" }
                removeAllocation(host, anchor as MethodInsnNode)
                Opcodes.H_NEWINVOKESPECIAL
            }
            else -> error("Unsupported operation opcode ${anchor.opcode}: ${site.adviceId}")
        }
        val static = constructor || anchor.opcode == Opcodes.INVOKESTATIC || anchor.opcode == Opcodes.GETSTATIC || anchor.opcode == Opcodes.PUTSTATIC
        val inputs = mutableListOf<Type>()
        val handle: Handle
        val output: Type
        when (anchor) {
            is MethodInsnNode -> {
                handle = Handle(tag, anchor.owner, anchor.name, anchor.desc, anchor.itf)
                if (!static) inputs.add(Type.getObjectType(anchor.owner))
                inputs.addAll(Type.getArgumentTypes(anchor.desc))
                output = if (constructor) Type.getObjectType(anchor.owner) else Type.getReturnType(anchor.desc)
            }
            is FieldInsnNode -> {
                handle = Handle(tag, anchor.owner, anchor.name, anchor.desc, false)
                if (!static) inputs.add(Type.getObjectType(anchor.owner))
                val write = anchor.opcode == Opcodes.PUTSTATIC || anchor.opcode == Opcodes.PUTFIELD
                if (write) inputs.add(Type.getType(anchor.desc))
                output = if (write) Type.VOID_TYPE else Type.getType(anchor.desc)
            }
            else -> error("Unsupported operation anchor")
        }
        val slots = inputs.map { type -> host.maxLocals.also { host.maxLocals += type.size } }
        val node = MethodNode()
        // Use physical host slots directly, not GeneratorAdapter.newLocal (the old method is already laid out).
        val gen = GeneratorAdapter(node, host.access, host.name, host.desc)
        val hit = gen.newLabel()
        val miss = gen.newLabel()
        val success = gen.newLabel()
        val done = gen.newLabel()
        for (i in inputs.indices.reversed()) node.visitVarInsn(inputs[i].getOpcode(Opcodes.ISTORE), slots[i])
        val packet = host.maxLocals++
        val owner = Type.getObjectType(site.target.owner)
        gen.push(inputs.size + HEADER)
        gen.newArray(obj)
        gen.dup()
        gen.push(0)
        gen.visitLdcInsn(handle)
        gen.arrayStore(obj)
        gen.dup()
        gen.push(1)
        gen.push(static)
        gen.valueOf(Type.BOOLEAN_TYPE)
        gen.arrayStore(obj)
        if (sites.size > 1) {
            // Carry the host's exact Bridge binding, not another plugin loader's same-named class.
            gen.dup()
            gen.push(2)
            gen.visitLdcInsn(Handle(Opcodes.H_INVOKESTATIC, bridge.internalName, dispatch.name, dispatch.descriptor, false))
            gen.arrayStore(obj)
            gen.dup()
            gen.push(3)
            gen.push(owner)
            gen.arrayStore(obj)
            gen.dup()
            gen.push(4)
            gen.push(sites.size)
            gen.newArray(Type.getType(String::class.java))
            for ((index, next) in sites.withIndex()) {
                gen.dup()
                gen.push(index)
                gen.push(DispatcherEmitter.sigOf(next))
                gen.arrayStore(obj)
            }
            gen.arrayStore(obj)
        }
        for (i in inputs.indices) {
            gen.dup()
            gen.push(i + HEADER)
            node.visitVarInsn(inputs[i].getOpcode(Opcodes.ILOAD), slots[i])
            gen.valueOf(inputs[i])
            gen.arrayStore(obj)
        }
        node.visitVarInsn(Opcodes.ASTORE, packet)
        // Try until the first active handler. It then controls the remaining chain.
        for ((index, next) in sites.withIndex()) {
            if (sites.size > 1) {
                node.visitVarInsn(Opcodes.ALOAD, packet)
                gen.push(5)
                gen.push(index + 1)
                gen.valueOf(Type.INT_TYPE)
                gen.arrayStore(obj)
            }
            gen.push(owner)
            gen.push(DispatcherEmitter.sigOf(next))
            if (host.access and Opcodes.ACC_STATIC == 0) gen.loadThis() else gen.visitInsn(Opcodes.ACONST_NULL)
            node.visitVarInsn(Opcodes.ALOAD, packet)
            gen.invokeStatic(bridge, dispatch)
            gen.dup()
            gen.instanceOf(array)
            gen.ifZCmp(GeneratorAdapter.NE, hit)
            gen.pop()
        }
        gen.goTo(miss)
        gen.mark(hit)
        gen.checkCast(array)
        gen.dup()
        gen.push(1)
        gen.arrayLoad(obj)
        gen.dup()
        gen.ifNull(success)
        gen.checkCast(Type.getType(Throwable::class.java))
        gen.throwException()
        gen.mark(success)
        gen.pop()
        if (output == Type.VOID_TYPE) gen.pop() else {
            gen.push(0)
            gen.arrayLoad(obj)
            gen.unbox(output)
        }
        gen.goTo(done)
        // An inactive predicate or unloaded registration falls through to the original INVOKE.
        gen.mark(miss)
        if (constructor) {
            gen.newInstance(output)
            gen.dup()
        }
        for (i in inputs.indices) node.visitVarInsn(inputs[i].getOpcode(Opcodes.ILOAD), slots[i])
        host.instructions.insertBefore(anchor, node.instructions)
        gen.mark(done)
        host.instructions.insert(anchor, node.instructions)
    }

    /** Never pass an uninitialized reference through the bridge. Only accept NEW/DUP with
     * one straight-line constant or local load per parameter, no branches, labels or nested calls. */
    private fun removeAllocation(host: MethodNode, call: MethodInsnNode) {
        val message = "Expected NEW ${call.owner}, DUP, simple inputs, <init>${call.desc}"
        var cursor = call.previous
        repeat(Type.getArgumentTypes(call.desc).size) {
            val input = requireNotNull(cursor) { message }
            require(input.opcode in Opcodes.ACONST_NULL..Opcodes.LDC || input.opcode in Opcodes.ILOAD..Opcodes.ALOAD) { message }
            cursor = input.previous
        }
        val dup = requireNotNull(cursor) { message }
        val allocation = dup.previous
        require(dup.opcode == Opcodes.DUP && allocation is TypeInsnNode && allocation.opcode == Opcodes.NEW && allocation.desc == call.owner) { message }
        host.instructions.remove(dup)
        host.instructions.remove(allocation)
    }

    // Original MethodHandle, static flag, dispatch handle, owner, signatures, next index.
    const val HEADER = 6
}

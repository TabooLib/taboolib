package taboolib.module.incision.operation

import taboolib.module.incision.api.DescriptorCodec
import taboolib.module.incision.api.Anchor
import taboolib.module.incision.api.Theatre
import taboolib.module.incision.dsl.ScalpelBuilder
import taboolib.module.incision.runtime.AdviceKind
import java.lang.invoke.MethodHandle

/** Exact instruction selector. The receiver is not argument zero. */
class InvokeSite private constructor(val descriptor: String, val ordinal: Int, val anchor: Anchor) {
    constructor(descriptor: String, ordinal: Int = 0) : this(descriptor, ordinal, Anchor.INVOKE)
    internal val method = when (anchor) {
        Anchor.FIELD_GET, Anchor.FIELD_PUT -> requireNotNull(DescriptorCodec.parseField(descriptor)) { "Bad field: $descriptor" }.let {
            require(it.name.isNotBlank() && it.descriptor != "V") { "Invalid field: $descriptor" }
            DescriptorCodec.Parsed(it.owner, it.name, it.descriptor)
        }
        else -> requireNotNull(DescriptorCodec.parseMethod(descriptor)) { "Bad invoke: $descriptor" }
    }
    internal val returnsVoid = anchor == Anchor.FIELD_PUT || (anchor == Anchor.INVOKE && method.descriptor.endsWith(")V"))

    init {
        require(ordinal >= 0 && '*' !in descriptor && '?' !in descriptor) {
            "Operation requires one exact selector: $descriptor ($ordinal)"
        }
        if (anchor == Anchor.NEW) require(method.name == "<init>" && method.descriptor.endsWith(")V")) { "Expected #<init>(...)V" }
        else require(!method.name.startsWith('<')) { "Use InvokeSite.constructor for constructors" }
    }

    companion object {
        fun fieldGet(descriptor: String, ordinal: Int = 0) = InvokeSite(descriptor, ordinal, Anchor.FIELD_GET)
        fun fieldPut(descriptor: String, ordinal: Int = 0) = InvokeSite(descriptor, ordinal, Anchor.FIELD_PUT)
        fun constructor(descriptor: String, ordinal: Int = 0) = InvokeSite(descriptor, ordinal, Anchor.NEW)
    }
}

/** A synchronous continuation: call at most once and never retain it outside the handler. */
class Operation<R> internal constructor(
    val receiver: Any?,
    val args: Array<Any?>,
    private val next: (Array<Any?>) -> Any?,
) {
    private val thread = Thread.currentThread()
    private var open = true

    fun call(): R = callWith(args)

    @Suppress("UNCHECKED_CAST")
    fun callWith(arguments: Array<Any?>): R {
        check(thread === Thread.currentThread() && open) { "Operation is closed, already called, or on another thread" }
        require(arguments.size == args.size) { "Expected ${args.size} arguments, got ${arguments.size}" }
        open = false
        return next(arguments) as R
    }

    internal fun close() { open = false }
}

/** Optional stable local name and cross-plugin ordering constraints for method operations. */
class OperationOrder(
    val id: String,
    before: Set<String> = emptySet(),
    after: Set<String> = emptySet(),
) {
    val before = before.toSet()
    val after = after.toSet()

    init {
        require(id.isNotBlank() && ':' !in id) { "Use a plugin-local operation id" }
        require((before + after).all { it.substringBefore(':').isNotBlank() && it.substringAfter(':', "").isNotBlank() }) {
            "Expected pluginName:id in before/after"
        }
    }
}

/** Wrap the host method (no site) or exactly one invocation inside it. */
fun <R> ScalpelBuilder.wrapOperation(
    descriptor: String, at: InvokeSite? = null, order: OperationOrder? = null, handler: (Operation<R>) -> R,
) {
    val kind = if (at == null) AdviceKind.SPLICE else AdviceKind.BYPASS
    pending += ScalpelBuilder.PendingAdvice(kind, descriptor, priority, OperationHandler(at, order, handler))
}

/** Transform one explicit input before the downstream operation. */
@Suppress("UNCHECKED_CAST")
fun <T> ScalpelBuilder.modifyArg(
    descriptor: String, index: Int, at: InvokeSite? = null, order: OperationOrder? = null, transform: (T) -> T,
) {
    require(index >= 0) { "Argument index cannot be negative" }
    modifyArgs(descriptor, at, order) { args ->
        require(index in args.indices) { "Argument $index outside ${args.size} inputs: $descriptor" }
        args[index] = transform(args[index] as T)
    }
}

fun ScalpelBuilder.modifyArgs(
    descriptor: String, at: InvokeSite? = null, order: OperationOrder? = null, edit: (Array<Any?>) -> Unit,
) = wrapOperation<Any?>(descriptor, at, order) { operation ->
    edit(operation.args)
    operation.call()
}

fun <T> ScalpelBuilder.modifyReturnValue(
    descriptor: String, order: OperationOrder? = null, transform: (T) -> T,
) {
    require(DescriptorCodec.parseMethod(descriptor)?.descriptor?.endsWith(")V") == false) {
        "Expected a value-returning host method: $descriptor"
    }
    wrapOperation<T>(descriptor, order = order) { transform(it.call()) }
}

fun <T> ScalpelBuilder.modifyExpressionValue(
    descriptor: String, at: InvokeSite, transform: (T) -> T,
) {
    require(!at.returnsVoid) { "Cannot transform a void expression" }
    wrapOperation<T>(descriptor, at) { transform(it.call()) }
}

/** A predicate can inspect operands, but cannot accidentally run a skipped operation. */
class OperationInputs internal constructor(val receiver: Any?, val args: Array<Any?>)

/** False omits only a void operation; a value-producing operation would need a replacement. */
fun ScalpelBuilder.wrapWithCondition(
    descriptor: String, at: InvokeSite? = null, order: OperationOrder? = null, condition: (OperationInputs) -> Boolean,
) {
    require(at?.returnsVoid ?: (DescriptorCodec.parseMethod(descriptor)?.descriptor?.endsWith(")V") == true)) {
        "WrapWithCondition requires a void target"
    }
    wrapOperation<Any?>(descriptor, at, order) { if (condition(OperationInputs(it.receiver, it.args))) it.call() else null }
}

internal class OperationHandler<R>(
    val site: InvokeSite?,
    val order: OperationOrder?,
    private val handler: (Operation<R>) -> R,
) : (Theatre) -> Any? {
    override fun invoke(ctx: Theatre): Any? {
        if (site == null) {
            return run(Operation(ctx.self, ctx.args) { ctx.resume.proceed(*it) })
        }
        // Only JDK types cross the injected bytecode boundary. Return even errors as data:
        // Bridge.dispatchBypass treats a thrown handler exception as a miss and would retry the call.
        val result = arrayOfNulls<Any?>(2)
        try {
            val handle = ctx.args[0] as MethodHandle
            val static = ctx.args[1] as Boolean
            val start = OperationEmitter.HEADER + if (static) 0 else 1
            val receiver = if (static) null else ctx.args[OperationEmitter.HEADER]
            val args = ctx.args.copyOfRange(start, ctx.args.size)
            result[0] = run(Operation(receiver, args) { values ->
                val dispatch = ctx.args[2] as? MethodHandle
                if (dispatch != null) {
                    val signatures = ctx.args[4] as Array<*>
                    val packet = ctx.args.copyOf()
                    values.copyInto(packet, start)
                    for (index in (ctx.args[5] as Int) until signatures.size) {
                        packet[5] = index + 1
                        val outcome = dispatch.invokeWithArguments(packet[3], signatures[index], ctx.self, packet)
                        if (outcome !is Array<*>) continue
                        (outcome[1] as? Throwable)?.let { throw it }
                        return@Operation outcome[0]
                    }
                }
                val inputs = if (static) values else arrayOf(receiver, *values)
                handle.asFixedArity().invokeWithArguments(*inputs)
            })
        } catch (failure: Throwable) {
            result[1] = failure
        }
        return ctx.resume.skip(result)
    }

    private fun run(operation: Operation<R>): R = try {
        handler(operation)
    } finally {
        operation.close()
    }
}

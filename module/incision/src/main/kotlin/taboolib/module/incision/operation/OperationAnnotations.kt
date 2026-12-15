package taboolib.module.incision.operation

import taboolib.module.incision.annotation.AdviceOrder
import taboolib.module.incision.annotation.ModifyArg
import taboolib.module.incision.annotation.ModifyArgs
import taboolib.module.incision.annotation.ModifyExpressionValue
import taboolib.module.incision.annotation.ModifyReturnValue
import taboolib.module.incision.annotation.WrapOperation
import taboolib.module.incision.annotation.WrapWithCondition
import taboolib.module.incision.api.Anchor
import taboolib.module.incision.dsl.ScalpelBuilder
import taboolib.module.incision.dsl.materialize
import taboolib.module.incision.runtime.AdviceEntry
import taboolib.module.incision.runtime.AdviceOrdering
import taboolib.module.incision.runtime.ShareSupport
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Use the DSL lowering instead of maintaining another set of invocation semantics. */
internal object OperationAnnotations {
    val types = listOf(WrapOperation::class.java, ModifyArg::class.java, ModifyArgs::class.java,
        ModifyExpressionValue::class.java, ModifyReturnValue::class.java, WrapWithCondition::class.java)

    fun entries(id: String, priority: Int, enabled: Boolean, instance: Any, method: Method): List<AdviceEntry> {
        val declaration = method.declaredAnnotations.filter { it.annotationClass.java in types }.single()
        require(method.parameterCount >= 1) { "Expected operation handler parameter: $method" }
        val shared = method.parameterCount > 1
        if (shared) ShareSupport.validate(method)
        method.isAccessible = true
        val builder = ScalpelBuilder()
        builder.priority(priority)
        if (shared) builder.shareInvocation()
        fun invoke(value: Any?): Any? = try {
            if (shared) method.invoke(instance, value, *ShareSupport.args(method)) else method.invoke(instance, value)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
        val parameter = method.parameterTypes.first()
        val returns = method.returnType
        fun requireTransform() = require(returns != Void.TYPE && parameter == returns) {
            "Expected (T) -> T: $method"
        }
        with(builder) {
            when (val a = declaration) {
                is WrapOperation -> {
                    require(parameter == Operation::class.java) { "Expected Operation<R>: $method" }
                    wrapOperation<Any?>(a.target, selector(a.at, a.anchor, a.ordinal)) { invoke(it) }
                }
                is ModifyArg -> {
                    requireTransform()
                    modifyArg<Any?>(a.target, a.index, selector(a.at, a.anchor, a.ordinal)) { invoke(it) }
                }
                is ModifyArgs -> {
                    require(parameter == Array<Any?>::class.java && returns == Void.TYPE) { "Expected (Object[]) -> void: $method" }
                    modifyArgs(a.target, selector(a.at, a.anchor, a.ordinal)) { invoke(it) }
                }
                is ModifyExpressionValue -> {
                    requireTransform()
                    modifyExpressionValue<Any?>(a.target, requireNotNull(selector(a.at, a.anchor, a.ordinal))) { invoke(it) }
                }
                is ModifyReturnValue -> {
                    requireTransform()
                    modifyReturnValue<Any?>(a.target) { invoke(it) }
                }
                is WrapWithCondition -> {
                    require(parameter == Array<Any?>::class.java && returns == Boolean::class.javaPrimitiveType) {
                        "Expected (Object[]) -> boolean: $method"
                    }
                    wrapWithCondition(a.target, selector(a.at, a.anchor, a.ordinal)) { invoke(it.args) as Boolean }
                }
            }
        }
        return builder.materialize(id, instance).second.onEach { it.enabled = enabled }
    }

    fun ordered(entries: List<AdviceEntry>, instance: Any, order: AdviceOrder): List<AdviceEntry> {
        require(entries.size <= 1) { "@AdviceOrder requires one physical target per method; use distinct IDs for aliases" }
        val plugin = taboolib.common.TabooLib.activeContextOrNull()?.pluginId ?: instance.javaClass.name
        val constraints = OperationOrder(order.id, order.before.toSet(), order.after.toSet())
        val id = "$plugin:${order.id}"
        return entries.map { source ->
            val site = source.siteSpec?.let { it.copy(adviceId = id).inheritSelection(it) }
            source.copy(id = id, pluginName = plugin, siteSpec = site).also {
                it.sharesInvocation = source.sharesInvocation
                AdviceOrdering.declare(it, constraints.before, constraints.after)
            }
        }
    }

    private fun selector(at: String, anchor: Anchor, ordinal: Int): InvokeSite? {
        if (at.isEmpty()) {
            require(anchor == Anchor.INVOKE && ordinal == 0) { "Explicit anchor and ordinal require at" }
            return null
        }
        return when (anchor) {
            Anchor.INVOKE -> InvokeSite(at, ordinal)
            Anchor.NEW -> InvokeSite.constructor(at, ordinal)
            Anchor.FIELD_GET -> InvokeSite.fieldGet(at, ordinal)
            Anchor.FIELD_PUT -> InvokeSite.fieldPut(at, ordinal)
            else -> error("Unsupported operation anchor: $anchor")
        }
    }
}

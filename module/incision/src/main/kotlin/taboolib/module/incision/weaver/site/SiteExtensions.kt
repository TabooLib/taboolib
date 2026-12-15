package taboolib.module.incision.weaver.site

import org.objectweb.asm.Type
import org.tabooproject.reflex.ClassMethod
import org.tabooproject.reflex.ReflexClass
import taboolib.common.TabooLib
import taboolib.common.runtime.ScopedContext
import taboolib.module.incision.annotation.*
import taboolib.module.incision.api.*
import taboolib.module.incision.lifecycle.AutoHealHandler
import taboolib.module.incision.runtime.AdviceEntry
import taboolib.module.incision.runtime.AdviceKind
import taboolib.module.incision.runtime.ShareSupport
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.ParameterizedType

internal object SiteExtensions {
    fun spec(point: Site, target: MethodCoordinate, id: String) = SiteSpec(
        point.anchor, point.target.owner.replace('.', '/'), point.target.name, point.target.descriptor,
        point.target.matchMode, point.shift, point.ordinal, point.minMatches, point.maxMatches,
        AdviceKind.GRAFT, target, point.offset, adviceId = id,
    )

    fun selection(point: Site, slice: Slice?, group: MatchGroup?, locals: List<LocalSlot>, constant: Any? = null): SiteSelection {
        require(point.ordinal >= -1 && point.offset == 0 && point.anchor != Anchor.HEAD)
        require(point.minMatches >= 0 && (point.maxMatches == -1 || point.maxMatches >= point.minMatches))
        require(constant == null || constant is Int || constant is Long || constant is Float || constant is Double || constant is String)
        fun boundary(site: Site) = spec(site, MethodCoordinate(site.target.owner, site.target.name, site.target.descriptor), "")
        return SiteSelection(slice?.let { boundary(it.from) to boundary(it.to) }, locals, group, constant)
    }

    fun group(selection: SiteSelection?, method: Method?, site: SiteSpec?): SiteSelection? {
        val group = method?.getAnnotation(MatchGroup::class.java) ?: return selection
        require(site != null && selection != null) { "@MatchGroup requires a Site" }
        return selection.copy(group = group)
    }

    fun slot(local: Local, writable: Boolean, inferred: Type? = null): LocalSlot {
        val type = if (local.descriptor.isEmpty()) requireNotNull(inferred) { "Specify @Local descriptor" }
            else Type.getType(local.descriptor).also { require(it.descriptor == local.descriptor) { "Invalid @Local descriptor" } }
        require(inferred == null || inferred == type) { "@Local type mismatch: expected=$inferred actual=$type" }
        return LocalSlot(local.slot, type, local.ordinal, local.name, writable)
    }

    private fun unboxed(type: Class<*>): Type = when (type) {
        java.lang.Boolean::class.java -> Type.BOOLEAN_TYPE
        java.lang.Byte::class.java -> Type.BYTE_TYPE
        java.lang.Short::class.java -> Type.SHORT_TYPE
        java.lang.Character::class.java -> Type.CHAR_TYPE
        java.lang.Integer::class.java -> Type.INT_TYPE
        java.lang.Long::class.java -> Type.LONG_TYPE
        java.lang.Float::class.java -> Type.FLOAT_TYPE
        java.lang.Double::class.java -> Type.DOUBLE_TYPE
        else -> Type.getType(type)
    }

    fun locals(method: Method, site: SiteSpec): List<LocalSlot> = method.parameters.drop(1).mapNotNull { p ->
        if (p.isAnnotationPresent(Share::class.java)) {
            require(!p.isAnnotationPresent(Local::class.java))
            ShareSupport.validate(p)
            return@mapNotNull null
        }
        require(site.kind == AdviceKind.GRAFT) { "Only @Graft supports @Local: $method" }
        val local = requireNotNull(p.getAnnotation(Local::class.java)) { "Missing @Local: $p" }
        val writable = p.type == LocalRef::class.java
        require(!local.writable || writable) { "Writable @Local requires LocalRef<T>" }
        val type = if (!writable) Type.getType(p.type) else {
            val generic = (p.parameterizedType as? ParameterizedType)?.actualTypeArguments?.single() as? Class<*>
            generic?.let(::unboxed)
        }
        slot(local, writable, type)
    }

    fun invoke(method: Method, instance: Any, ctx: Theatre, locals: List<LocalSlot>): Any? =
        withLocals(ctx, locals) { view, values ->
            var index = 0
            val params = method.parameters.drop(1).map { p ->
                if (p.isAnnotationPresent(Share::class.java)) ShareSupport.resolve(p) else values[index++]
            }
            method.invoke(instance, view, *params.toTypedArray())
        }

    fun withLocals(ctx: Theatre, locals: List<LocalSlot>, block: (Theatre, Array<Any?>) -> Any?): Any? {
        if (locals.isEmpty()) return block(ctx, emptyArray())
        val count = ctx.args.size - locals.size
        val view = object : Theatre by ctx {
            override val args = ctx.args.copyOfRange(0, count)
            @Suppress("UNCHECKED_CAST") override fun <T> arg(index: Int): T? = args.getOrNull(index) as? T
            @Suppress("UNCHECKED_CAST") override fun <T> argOrThrow(index: Int): T = args[index] as T
        }
        val values = ctx.args.copyOfRange(count, ctx.args.size)
        val refs = locals.indices.filter { locals[it].writable }.associateWith { LocalRef(values[it]) }
        refs.forEach { (i, ref) -> values[i] = ref }
        try {
            val result = block(view, values)
            if (refs.isEmpty()) return result
            refs.forEach { (i, ref) -> values[i] = ref.value }
            return values
        } finally {
            refs.values.forEach { it.expire() }
        }
    }

    fun entries(id: String, priority: Int, enabled: Boolean, owner: ReflexClass, instance: Any, m: ClassMethod): List<AdviceEntry>? {
        if (!m.isAnnotationPresent(ModifyVariable::class.java) && !m.isAnnotationPresent(ModifyConstant::class.java)) return null
        val method = owner.toClass().getDeclaredMethod(m.name, *m.parameterTypes).apply { isAccessible = true }
        require(method.parameterTypes.singleOrNull() == method.returnType && method.returnType != Void.TYPE) {
            "Site modifier requires (T) -> T: $method"
        }
        val variable = method.getAnnotation(ModifyVariable::class.java)
        val literal = method.getAnnotation(ModifyConstant::class.java)
        require((variable == null) != (literal == null))
        val type = Type.getType(method.returnType)
        val scope = variable?.scope ?: requireNotNull(literal).scope
        val target = requireNotNull(DescriptorCodec.parseMethod(scope.removePrefix("method:"))).toCoordinate()
        val point = variable?.site ?: requireNotNull(literal).let {
            Site(Anchor.INVOKE, ordinal = it.ordinal, minMatches = it.minMatches, maxMatches = it.maxMatches)
        }
        val value = literal?.let {
            when (type) {
                Type.INT_TYPE -> it.value.toInt()
                Type.LONG_TYPE -> it.value.toLong()
                Type.FLOAT_TYPE -> it.value.toFloat()
                Type.DOUBLE_TYPE -> it.value.toDouble()
                Type.getType(String::class.java) -> it.value
                else -> error("Unsupported constant type $type")
            }
        }
        val locals = variable?.let { listOf(slot(it.local, true, type)) }.orEmpty()
        val selection = selection(point, method.getAnnotation(Slice::class.java), method.getAnnotation(MatchGroup::class.java), locals, value)
        val context = TabooLib.activeContextOrNull()
        AutoHealHandler.bindPluginContext(context)
        fun execute(ctx: Theatre): Any = try {
            arrayOf(method.invoke(instance, ctx.args.last()))
        } catch (e: InvocationTargetException) { throw e.targetException }
        return listOf(AdviceEntry(id, AdviceKind.GRAFT, target, priority, handler = { ctx ->
            when {
                context == null -> execute(ctx)
                context.isClosed -> null
                else -> ScopedContext.callWith(context) { execute(ctx) }
            }
        }, classLoader = WeakReference(owner.toClass().classLoader), sourceKind = "annotation",
            siteSpec = spec(point, target, id).select(selection), enabled = enabled))
    }
}

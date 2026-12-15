package taboolib.module.incision.dsl

import taboolib.module.incision.annotation.SurgeryDesk
import taboolib.module.incision.api.DescriptorCodec
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.api.Theatre
import taboolib.module.incision.diagnostic.Trauma
import taboolib.module.incision.api.Anchor
import taboolib.module.incision.operation.OperationEmitter
import taboolib.module.incision.operation.OperationHandler
import taboolib.module.incision.runtime.AdviceEntry
import taboolib.module.incision.runtime.AdviceKind
import taboolib.module.incision.runtime.AdviceOrdering
import taboolib.module.incision.weaver.site.SiteSpec

/**
 * 构建期 DSL — 在 `scalpel { ... }` 块内可用。
 *
 * 把用户写的 `lead("...") { ... }` 等翻译成待注册的 AdviceEntry。
 * 不直接注册，等 `provideDelegate` 拿到 id 后统一提交。
 */
class ScalpelBuilder internal constructor() {

    internal val pending = mutableListOf<PendingAdvice>()
    internal var priority: Int = 0
    internal var sharedInvocation = false

    /** Request a shared per-invocation frame for all entries of this builder. */
    fun shareInvocation() { sharedInvocation = true }

    fun priority(p: Int) { this.priority = p }

    fun lead(descriptor: String, handler: (Theatre) -> Unit) {
        pending += PendingAdvice(AdviceKind.LEAD, descriptor, priority, handler = { handler(it) })
    }

    fun trail(descriptor: String, handler: (Theatre) -> Unit) {
        pending += PendingAdvice(AdviceKind.TRAIL, descriptor, priority, handler = { handler(it) })
    }

    fun splice(descriptor: String, handler: (Theatre) -> Any?) {
        pending += PendingAdvice(AdviceKind.SPLICE, descriptor, priority, handler)
    }

    fun bypass(descriptor: String, handler: (Theatre) -> Any?) {
        pending += PendingAdvice(AdviceKind.BYPASS, descriptor, priority, handler)
    }

    fun excise(descriptor: String, handler: (Theatre) -> Any?) {
        pending += PendingAdvice(AdviceKind.EXCISE, descriptor, priority, handler)
    }

    /** 批量 — 在多个描述符上注册同样 advice */
    fun on(vararg descriptors: String, block: OnBlock.() -> Unit) {
        val sub = OnBlock(this, descriptors.toList())
        sub.block()
    }

    /** 条件谓词 — 附加到最后一条 advice */
    infix fun Unit.where(predicate: (Theatre) -> Boolean) {
        val last = pending.lastOrNull() ?: return
        pending[pending.lastIndex] = last.copy(predicate = predicate)
    }

    class OnBlock internal constructor(val parent: ScalpelBuilder, val descriptors: List<String>) {
        fun lead(handler: (Theatre) -> Unit) = descriptors.forEach { parent.lead(it, handler) }
        fun trail(handler: (Theatre) -> Unit) = descriptors.forEach { parent.trail(it, handler) }
        fun splice(handler: (Theatre) -> Any?) = descriptors.forEach { parent.splice(it, handler) }
        fun bypass(handler: (Theatre) -> Any?) = descriptors.forEach { parent.bypass(it, handler) }
    }

    data class PendingAdvice(
        val kind: AdviceKind,
        val rawDescriptor: String,
        val priority: Int,
        val handler: (Theatre) -> Any?,
        val predicate: ((Theatre) -> Boolean)? = null,
    )
}

/**
 * 校验 holder 必须是 `@SurgeryDesk` object。
 */
internal fun requireSurgeryDesk(holder: Any, propertyName: String): Class<*> {
    val clazz: Class<*> = holder.javaClass
    val anno = clazz.getAnnotation(SurgeryDesk::class.java)
    if (anno == null) {
        throw Trauma.Declaration.InvalidHolder(clazz.name, "class (缺少 @SurgeryDesk)")
    }
    // object 单例特征：INSTANCE 字段存在且指向 holder
    val instance = try { clazz.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null) } catch (_: Throwable) { null }
    if (instance !== holder) {
        throw Trauma.Declaration.InvalidHolder(clazz.name, "class (@SurgeryDesk 必须标注在 object 上，属性=$propertyName)")
    }
    return clazz
}

/**
 * Pending advice → AdviceEntry 列表，合成 id + 目标坐标。
 */
internal fun ScalpelBuilder.materialize(ownerId: String, holder: Any): Pair<List<MethodCoordinate>, List<AdviceEntry>> {
    val targets = mutableListOf<MethodCoordinate>()
    val entries = mutableListOf<AdviceEntry>()
    val cl = java.lang.ref.WeakReference(holder.javaClass.classLoader)
    val ownerCtx = taboolib.common.TabooLib.activeContextOrNull()
    taboolib.module.incision.lifecycle.AutoHealHandler.bindPluginContext(ownerCtx)
    for ((idx, p) in pending.withIndex()) {
        val parsed = DescriptorCodec.parseMethod(p.rawDescriptor)
            ?: throw Trauma.Declaration.BadDescriptor(p.rawDescriptor, "缺少 '#' 或括号")
        val coord = parsed.toCoordinate()
        targets += coord
        val boundHandler: (Theatre) -> Any? = if (ownerCtx != null) {
            { theatre ->
                if (ownerCtx.isClosed) null else taboolib.common.runtime.ScopedContext.callWith(ownerCtx) { p.handler(theatre) }
            }
        } else {
            p.handler
        }
        val boundPredicate: ((Theatre) -> Boolean)? = p.predicate?.let { pred ->
            if (ownerCtx != null) {
                { theatre ->
                    if (ownerCtx.isClosed) false else taboolib.common.runtime.ScopedContext.callWith(ownerCtx) { pred(theatre) }
                }
            } else {
                pred
            }
        }
        val operation = p.handler as? OperationHandler<*>
        val plugin = if (operation != null) ownerCtx?.pluginId ?: holder.javaClass.name else ""
        val id = operation?.order?.let { "$plugin:${it.id}" } ?: "$ownerId@$idx"
        if (operation?.order != null) require(entries.none { it.id == id }) { "Duplicate operation id $id" }
        val site = operation?.site?.let {
            SiteSpec(
                anchor = if (it.anchor == Anchor.NEW) Anchor.INVOKE else it.anchor,
                ownerPattern = it.method.owner, namePattern = it.method.name,
                descPattern = it.method.descriptor, ordinal = it.ordinal, kind = AdviceKind.BYPASS,
                target = coord, adviceId = id, bypassTempSlot = OperationEmitter.OPERATION_SLOT,
            )
        } ?: (p.handler as? SiteHandler)?.site(coord, id)
        val entry = AdviceEntry(
            id = id,
            kind = p.kind,
            target = coord,
            priority = p.priority,
            handler = boundHandler,
            predicate = boundPredicate,
            classLoader = cl,
            explicitResumeRequired = false,
            pluginName = plugin,
            sourceKind = when {
                operation == null -> "dsl"
                site == null -> "operation"
                else -> "operation-site"
            },
            siteSpec = site,
        )
        operation?.order?.let { AdviceOrdering.declare(entry, it.before, it.after) }
        if (sharedInvocation) entry.sharesInvocation = true
        entries += entry
    }
    return targets to entries
}

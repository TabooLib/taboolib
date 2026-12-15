package taboolib.module.incision.dsl

import taboolib.module.incision.annotation.Local
import taboolib.module.incision.annotation.MatchGroup
import taboolib.module.incision.annotation.Site
import taboolib.module.incision.annotation.Slice
import taboolib.module.incision.api.Anchor
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.api.Theatre
import taboolib.module.incision.runtime.AdviceKind
import taboolib.module.incision.weaver.site.*

internal class SiteHandler(
    private val point: Site,
    private val selection: SiteSelection,
    private val handler: (Theatre) -> Any?,
) : (Theatre) -> Any? {
    override fun invoke(ctx: Theatre): Any? = handler(ctx)

    fun site(target: MethodCoordinate, id: String): SiteSpec = SiteExtensions.spec(point, target, id).select(selection)
}

/** DSL 没有供扫描器推断类型的 Java 参数，需要显式提供 Local.descriptor。 */
fun ScalpelBuilder.graft(
    scope: String, site: Site, locals: List<Local> = emptyList(), slice: Slice? = null, group: MatchGroup? = null,
    handler: (Theatre, List<Any?>) -> Unit,
) {
    val slots = locals.map { SiteExtensions.slot(it, it.writable) }
    val selection = SiteExtensions.selection(site, slice, group, slots)
    val callback = SiteHandler(site, selection) { ctx ->
        SiteExtensions.withLocals(ctx, slots) { view, values -> handler(view, values.asList()) }
    }
    pending += ScalpelBuilder.PendingAdvice(AdviceKind.GRAFT, scope, priority, callback)
}

/** 在指定锚点读取局部变量并按处理器结果写回。 */
@Suppress("UNCHECKED_CAST")
fun <T> ScalpelBuilder.modifyVariable(
    scope: String, site: Site, local: Local, slice: Slice? = null, group: MatchGroup? = null, handler: (T) -> T,
) {
    val slot = SiteExtensions.slot(local, true)
    val selection = SiteExtensions.selection(site, slice, group, listOf(slot))
    val callback = SiteHandler(site, selection) { ctx -> arrayOf<Any?>(handler(ctx.args.last() as T)) }
    pending += ScalpelBuilder.PendingAdvice(AdviceKind.GRAFT, scope, priority, callback)
}

/** 同时匹配 JVM 字面量类型和值。 */
@Suppress("UNCHECKED_CAST")
fun <T : Any> ScalpelBuilder.modifyConstant(
    scope: String, value: T, ordinal: Int = 0, minMatches: Int = 1, maxMatches: Int = 1,
    slice: Slice? = null, group: MatchGroup? = null, handler: (T) -> T,
) {
    val point = Site(Anchor.INVOKE, ordinal = ordinal, minMatches = minMatches, maxMatches = maxMatches)
    val selection = SiteExtensions.selection(point, slice, group, emptyList(), value)
    val callback = SiteHandler(point, selection) { ctx -> arrayOf<Any?>(handler(ctx.args.last() as T)) }
    pending += ScalpelBuilder.PendingAdvice(AdviceKind.GRAFT, scope, priority, callback)
}

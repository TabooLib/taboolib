package taboolib.module.incision.runtime

import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.api.Theatre
import taboolib.module.incision.pred.Predicate
import taboolib.module.incision.weaver.site.SiteSpec

/**
 * Advice 类型。
 */
enum class AdviceKind { LEAD, TRAIL, SPLICE, GRAFT, BYPASS, TRIM, EXCISE }

/**
 * 运行时单条 advice 记录 — dispatcher 表中的条目。
 */
data class AdviceEntry(
    val id: String,
    val kind: AdviceKind,
    val target: MethodCoordinate,
    val priority: Int,
    val handler: (Theatre) -> Any?,
    val predicate: ((Theatre) -> Boolean)? = null,
    /**
     * 编译后的字符串谓词（来自 DSL 的 `where("...")` 字面量）。
     * 与 [predicate] 互不影响：dispatcher 先 test 此字段，再 test 闭包 [predicate]。
     * 解析与编译在 advice 注册期完成；运行期零反射、零 AST 遍历。
     */
    val compiledPredicate: Predicate? = null,
    /** [compiledPredicate] 的源码，仅用于诊断输出。 */
    val predicateSource: String? = null,
    val pluginName: String = "",
    val classLoader: java.lang.ref.WeakReference<ClassLoader>? = null,
    val explicitResumeRequired: Boolean = false,
    val sourceKind: String = "dsl",
    val aliasGroup: String? = null,
    val siteSpec: SiteSpec? = null,
    /** TRAIL 是否在异常出口 (ATHROW) 触发；默认 true。对非 TRAIL 无效。 */
    val onThrow: Boolean = true,
    @Volatile var enabled: Boolean = true,
) {
    // 不加入 data class 主构造，保留旧插件的构造器、copy 和 componentN 描述符。
    internal var ordering: AdviceOrdering.Constraints? = null
    internal var sharesInvocation: Boolean = false
    internal fun sameOwner(other: AdviceEntry): Boolean = id == other.id && pluginName == other.pluginName &&
        (classLoader === other.classLoader || classLoader?.get()?.let { it === other.classLoader?.get() } == true)
}

/**
 * 单个目标方法的 advice 链 — 按优先级降序，同优先级按注册顺序。
 */
class AdviceChain(val target: MethodCoordinate) {

    private class Snapshot(entries: List<AdviceEntry>) {
        val all = java.util.Collections.unmodifiableList(AdviceOrdering.sort(entries))
        val byId = all.groupBy { it.id }
        val lead = all.filter { it.kind == AdviceKind.LEAD }
        val trail = all.filter { it.kind == AdviceKind.TRAIL }
        val throwing = trail.filter { it.onThrow }
        val bypass = all.filter { it.kind == AdviceKind.BYPASS }
        val splice = all.filter { it.kind == AdviceKind.SPLICE || it.kind == AdviceKind.EXCISE ||
            (it.kind == AdviceKind.BYPASS && it.siteSpec == null) }
    }

    @Volatile private var snapshot = Snapshot(emptyList())
        set(value) {
            field = value
            CanonicalBridge.invalidatePlans()
        }

    internal fun select(id: String?, phase: String?, bypass: Boolean = false, includeDisabled: Boolean = false): List<AdviceEntry> {
        val view = snapshot
        val chosen = when {
            id != null -> view.byId[id].orEmpty()
            phase == "LEAD" -> view.lead
            phase == "TRAIL" -> view.trail
            phase == "TRAIL_THROW" -> view.throwing
            phase == "SPLICE" -> view.splice
            bypass -> view.bypass
            else -> view.all
        }
        return if (includeDisabled || chosen.all { it.enabled }) chosen else chosen.filter { it.enabled }
    }

    @Synchronized
    fun add(entry: AdviceEntry) {
        // 聚合计划重装会再次同步逻辑/运行时别名；同一 id 必须替换而不是重复执行。
        val current = snapshot.all
        if (current.any { it === entry }) return
        val updated = ArrayList<AdviceEntry>(current.size + 1)
        for (e in current) {
            if (!e.sameOwner(entry)) updated.add(e)
        }
        updated.add(entry)
        snapshot = Snapshot(updated)
    }

    @Synchronized
    fun remove(id: String): Boolean = removeMatching { it.id == id }

    @Synchronized
    internal fun removeExact(entry: AdviceEntry): Boolean = removeMatching { it === entry }

    private inline fun removeMatching(matches: (AdviceEntry) -> Boolean): Boolean {
        val current = snapshot.all
        val updated = current.filterNot(matches)
        if (updated.size == current.size) return false
        snapshot = Snapshot(updated)
        return true
    }

    @Synchronized
    fun removeByClassLoader(cl: ClassLoader): Int {
        val current = snapshot.all
        var n = 0
        val kept = ArrayList<AdviceEntry>(current.size)
        for (e in current) {
            if (e.classLoader?.get() === cl) {
                n++
            } else {
                kept.add(e)
            }
        }
        if (n > 0) {
            snapshot = Snapshot(kept)
        }
        return n
    }

    fun list(): List<AdviceEntry> = snapshot.all

    fun isEmpty(): Boolean = snapshot.all.isEmpty()
}

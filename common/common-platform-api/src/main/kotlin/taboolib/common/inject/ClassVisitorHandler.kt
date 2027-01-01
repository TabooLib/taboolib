package taboolib.common.inject

import org.tabooproject.reflex.ReflexClass
import org.tabooproject.reflex.index.ClassIndex
import taboolib.boot.Environment
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.io.PluginClassIndex
import taboolib.common.io.TABOOLIB_INDEX_ENTRY
import taboolib.common.platform.DelayTo
import taboolib.common.platform.Ghost
import taboolib.common.platform.SkipTo
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.t
import java.util.Collections
import java.util.NavigableMap
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TabooLib
 * taboolib.common.inject.ClassVisitorHandler
 *
 * 6.5 编译期索引驱动的 [ClassVisitor] 注册表与生命周期调度器：
 * - 索引解析与缓存委托给 [ClassIndexResolver]，准入条件求值委托给 [ClassFilter]；
 * - 声明了过滤目标的 [ClassVisitor] 按倒排索引精准投递，未声明的自定义 Visitor 遍历全部候选类；
 * - 所有运行态按 [PluginContext] 隔离，并在 `DISABLE` 阶段释放索引与延迟队列。
 *
 * @author sky
 * @since 2021/8/14 12:18 上午
 */
@Suppress("CallToPrintStackTrace", "DEPRECATION")
object ClassVisitorHandler {

    /** TabooLib 编译期类索引在 JAR 与类路径中的标准路径。 */
    const val INDEX_ENTRY: String = TABOOLIB_INDEX_ENTRY

    val warnedUnfilteredVisitors = ConcurrentHashMap.newKeySet<String>()
    val STATE_KEY = ContextKey.of<VisitorState>("ClassVisitorHandler.state")
    val PRELOAD_STAGES = setOf(LifeCycle.INIT, LifeCycle.LOAD, LifeCycle.ENABLE, LifeCycle.ACTIVE)

    class VisitorState {
        val initialized = AtomicBoolean(false)
        val groups: NavigableMap<Byte, VisitorGroup> = Collections.synchronizedNavigableMap(TreeMap())
        val delayedClasses: MutableMap<LifeCycle, MutableSet<ReflexClass>> = Collections.synchronizedMap(HashMap())
    }

    fun stateOf(ctx: PluginContext): VisitorState {
        return ctx.getOrPut(STATE_KEY) { VisitorState() }
    }

    // ==================== 生命周期初始化与注册 ====================

    /** 为指定插件上下文注册全生命周期 [ClassVisitor] 调度任务（幂等）。 */
    @JvmStatic
    @JvmOverloads
    fun init(ctx: PluginContext = TabooLib.activeContext()) {
        if (!stateOf(ctx).initialized.compareAndSet(false, true)) return
        for (lifeCycle in LifeCycle.values()) {
            if (lifeCycle == LifeCycle.NONE) continue
            // 只有 CONST 生命周期下优先级为 1，因为要在 PlatformFactory 之后运行
            val priority = if (lifeCycle == LifeCycle.CONST) 1 else 0
            TabooLib.registerLifeCycleTask(lifeCycle, priority, { injectAll(lifeCycle, ctx) }, ctx)
        }
        TabooLib.debug("ClassVisitorHandler 初始化完成。")
    }

    /** 注册依赖注入接口。 */
    @JvmStatic
    @JvmOverloads
    fun register(classVisitor: ClassVisitor, ctx: PluginContext = TabooLib.activeContext()) {
        if (!classVisitor.hasTargetFilter() && !classVisitor.allowFullScan()) {
            val visitorName = classVisitor.javaClass.name
            if (warnedUnfilteredVisitors.add(visitorName)) {
                TabooLib.warning(
                    """
                        ClassVisitor "$visitorName"（插件: ${ctx.pluginId}, 阶段: ${classVisitor.getLifeCycle()}）未声明任何 target* 过滤条件，已退化为全索引扫描；请覆写 target*Annotations()/targetSuperTypes() 或显式覆写 allowFullScan() = true。
                        ClassVisitor "$visitorName" (plugin: ${ctx.pluginId}, lifeCycle: ${classVisitor.getLifeCycle()}) declares no target* filter and falls back to full index scan; override target*Annotations()/targetSuperTypes() or allowFullScan() = true.
                    """.t()
                )
            }
        }
        val group = stateOf(ctx).groups.computeIfAbsent(classVisitor.priority) { VisitorGroup(classVisitor.priority) }
        group.all.add(classVisitor)
    }

    /** 收集当前上下文 `INIT ~ ACTIVE` 阶段带过滤条件的 [ClassVisitor] 目标类并提交后台预加载。 */
    fun preloadTargets(ctx: PluginContext, index: ContextClassIndex = ClassIndexResolver.indexView(ctx)) {
        val state = ctx.get(STATE_KEY) ?: return
        val targets = LinkedHashSet<String>()
        val methodsFor = HashSet<String>()
        val fieldsFor = HashSet<String>()
        val groups = synchronized(state.groups) { ArrayList(state.groups.values) }
        for (group in groups) {
            for (visitor in group.all) {
                if (visitor.getLifeCycle() !in PRELOAD_STAGES || !visitor.hasTargetFilter()) continue
                val hit = index.selectTargets(visitor)
                if (hit.isEmpty()) continue
                targets.addAll(hit)
                if (visitor.targetMethodAnnotations().isNotEmpty()) methodsFor.addAll(hit)
                if (visitor.targetFieldAnnotations().isNotEmpty()) fieldsFor.addAll(hit)
            }
        }
        if (targets.isNotEmpty()) {
            ClassPreloader.preload(ctx, index, targets, methodsFor, fieldsFor)
        }
    }

    // ==================== 索引与准入条件（公开 API 门面） ====================

    /** 获取共享框架核（CorePool）已挂载全部模块的合并编译期索引（URL 列表变更时自动刷新）。 */
    @JvmStatic
    fun getCoreIndex(): ClassIndex {
        return ClassIndexResolver.getCoreIndex()
    }

    /**
     * 严格读取指定插件本体 JAR 的编译期索引（`META-INF/taboolib/index`）；
     * 缺失索引时直接抛错，不做运行期全包扫盘回退。
     */
    @JvmStatic
    fun getPluginIndex(ctx: PluginContext): ClassIndex {
        return PluginClassIndex.get(ctx)
    }

    /** 获取指定插件上下文的合并编译期索引（共享框架核索引 + 插件本体索引）。 */
    @JvmStatic
    @JvmOverloads
    fun getClassIndex(ctx: PluginContext = TabooLib.activeContext()): ClassIndex {
        return ClassIndexResolver.getClassIndex(ctx)
    }

    /** 获取指定插件上下文中能够被 [ClassVisitor] 访问到的全部类。 */
    @JvmStatic
    @JvmOverloads
    fun getClasses(ctx: PluginContext = TabooLib.activeContext()): Set<ReflexClass> {
        return ClassIndexResolver.getClasses(ctx)
    }

    /** 检查指定类是否允许在当前平台运行。 */
    @JvmStatic
    fun checkPlatform(cls: ReflexClass): Boolean {
        return ClassFilter.checkPlatform(cls)
    }

    /** 检查指定类是否满足 `@Requires` 条件。 */
    @JvmStatic
    @JvmOverloads
    fun checkRequires(cls: ReflexClass, ctx: PluginContext? = null): Boolean {
        return ClassFilter.checkRequires(cls, ctx)
    }

    fun isClassPresent(className: String, ctx: PluginContext? = null): Boolean {
        return ClassFilter.isClassPresent(className, ctx)
    }

    fun checkSystemProperty(condition: String): Boolean {
        return ClassFilter.checkSystemProperty(condition)
    }

    fun checkEnvironmentVariable(condition: String): Boolean {
        return ClassFilter.checkEnvironmentVariable(condition)
    }

    // ==================== 注入调度 ====================

    /** 对给定类进行全量依赖注入。 */
    @JvmStatic
    @JvmOverloads
    fun injectAll(clazz: ReflexClass, ctx: PluginContext = TabooLib.activeContext()) {
        ScopedContext.runWith(ctx) {
            for (group in stateOf(ctx).groups.values) {
                inject(clazz, group, null, false, ctx)
            }
        }
    }

    /** 根据生命周期对所有类进行依赖注入。 */
    @JvmStatic
    @JvmOverloads
    fun injectAll(lifeCycle: LifeCycle, ctx: PluginContext = TabooLib.activeContext()) {
        ScopedContext.runWith(ctx) {
            val startTime = System.currentTimeMillis()
            val state = stateOf(ctx)
            val index = ClassIndexResolver.indexView(ctx)

            replayDelayedClasses(lifeCycle, state, index)

            val visitorTimes = HashMap<String, Long>()
            var visitedCount = 0
            ClassIndexResolver.openSession(ctx, index).use { session ->
                for (group in state.groups.values) {
                    for (visitor in group[lifeCycle]) {
                        val visitorStart = System.currentTimeMillis()
                        if (visitor is BatchClassVisitor) {
                            val batch = ArrayList<ReflexClass>()
                            for (name in index.selectTargets(visitor)) {
                                val clazz = session.resolveFiltered(name) ?: continue
                                visitedCount++
                                if (!shouldSkipOrDelay(clazz, lifeCycle, isDelayTo = false, state)) {
                                    batch += clazz
                                }
                            }
                            if (batch.isNotEmpty()) {
                                visitor.visitAll(batch) { clazz -> visitClass(clazz, visitor, group, lifeCycle) }
                            }
                        } else {
                            for (name in index.selectTargets(visitor)) {
                                val clazz = session.resolveFiltered(name) ?: continue
                                visitedCount++
                                if (!shouldSkipOrDelay(clazz, lifeCycle, isDelayTo = false, state)) {
                                    visitClass(clazz, visitor, group, lifeCycle)
                                }
                            }
                        }
                        visitorTimes.merge(visitor.javaClass.simpleName, System.currentTimeMillis() - visitorStart, Long::plus)
                    }
                }
            }

            logSlowPhase(lifeCycle, visitedCount, index, startTime, visitorTimes)

            if (lifeCycle == LifeCycle.ACTIVE) {
                PluginClassIndex.flushReflexCache(ctx)
                ClassIndexResolver.flushCoreReflexCache()
            } else if (lifeCycle == LifeCycle.DISABLE) {
                PluginClassIndex.flushReflexCache(ctx)
                ClassIndexResolver.flushCoreReflexCache()
                state.delayedClasses.clear()
                ClassIndexResolver.clear(ctx)
            }
        }
    }

    /** 对给定类进行依赖注入。 */
    @JvmStatic
    @JvmOverloads
    fun inject(
        clazz: ReflexClass,
        group: VisitorGroup,
        lifeCycle: LifeCycle?,
        isDelayTo: Boolean,
        ctx: PluginContext = TabooLib.activeContext(),
    ) {
        if (shouldSkipOrDelay(clazz, lifeCycle, isDelayTo, stateOf(ctx))) return
        for (visitor in group[lifeCycle]) {
            visitClass(clazz, visitor, group, lifeCycle)
        }
    }

    fun replayDelayedClasses(lifeCycle: LifeCycle, state: VisitorState, index: ContextClassIndex) {
        val delayed = state.delayedClasses.remove(lifeCycle) ?: return
        for (cycle in LifeCycle.values()) {
            if (cycle == LifeCycle.NONE || cycle.ordinal >= lifeCycle.ordinal) continue
            for (clazz in delayed) {
                if (shouldSkipOrDelay(clazz, cycle, isDelayTo = true, state)) continue
                val className = clazz.name
                for (group in state.groups.values) {
                    for (visitor in group[cycle]) {
                        if (className != null && className in index && !index.matches(className, visitor)) continue
                        visitClass(clazz, visitor, group, cycle)
                    }
                }
            }
        }
    }

    fun shouldSkipOrDelay(
        clazz: ReflexClass,
        lifeCycle: LifeCycle?,
        isDelayTo: Boolean,
        state: VisitorState,
    ): Boolean {
        if (clazz.structure.isAnnotationPresent(Ghost::class.java)) return true
        if (lifeCycle == null) return false
        if (clazz.structure.isAnnotationPresent(SkipTo::class.java)) {
            val skip = clazz.structure.getAnnotation(SkipTo::class.java).getEnum("value", LifeCycle.CONST).ordinal
            if (skip > lifeCycle.ordinal) return true
        }
        if (!isDelayTo && clazz.structure.isAnnotationPresent(DelayTo::class.java)) {
            val delayTo = clazz.structure.getAnnotation(DelayTo::class.java).getEnum("value", LifeCycle.CONST)
            if (delayTo.ordinal > lifeCycle.ordinal) {
                state.delayedClasses.computeIfAbsent(delayTo) { Collections.synchronizedSet(LinkedHashSet()) }.add(clazz)
                return true
            }
        }
        return false
    }

    fun visitClass(clazz: ReflexClass, visitor: ClassVisitor, group: VisitorGroup, lifeCycle: LifeCycle?) {
        try {
            visitor.visitStart(clazz)
        } catch (ex: Throwable) {
            ClassVisitException(clazz, group, lifeCycle, ex).printStackTrace()
        }
        for (field in clazz.structure.fields) {
            try {
                visitor.visit(field, clazz)
            } catch (ex: Throwable) {
                ClassVisitException(clazz, group, lifeCycle, field, ex).printStackTrace()
            }
        }
        for (method in clazz.structure.methods) {
            try {
                visitor.visit(method, clazz)
            } catch (ex: Throwable) {
                ClassVisitException(clazz, group, lifeCycle, method, ex).printStackTrace()
            }
        }
        try {
            visitor.visitEnd(clazz)
        } catch (ex: Throwable) {
            ClassVisitException(clazz, group, lifeCycle, ex).printStackTrace()
        }
    }

    fun logSlowPhase(
        lifeCycle: LifeCycle,
        visitedCount: Int,
        index: ContextClassIndex,
        startTime: Long,
        visitorTimes: Map<String, Long>,
    ) {
        val elapsed = System.currentTimeMillis() - startTime
        if (elapsed <= 50 || !Environment.isDebugMode()) return
        TabooLib.debug(
            "injectAll({0}): 命中 {1} 次类访问（索引总量 {2}）, 用时 {3} 毫秒",
            lifeCycle.name,
            visitedCount,
            index.allClassNames.size,
            elapsed,
        )
        visitorTimes.entries
            .filter { it.value > 10 }
            .sortedByDescending { it.value }
            .forEach { TabooLib.debug("  - {0}: {1} 毫秒", it.key, it.value) }
    }
}

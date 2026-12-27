package taboolib.module.incision.lifecycle

import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.module.incision.diagnostic.Forensics
import taboolib.module.incision.dsl.SutureImpl
import taboolib.module.incision.gate.GateBootstrapper
import taboolib.module.incision.runtime.SurgeryRegistry
import taboolib.module.incision.runtime.TheatreDispatcher
import taboolib.module.incision.weaver.BridgeClassLoader

/**
 * 自动卸载 — 当某 ClassLoader 被释放或某插件 disable 时，从 dispatcher 链中移除
 * 该 ClassLoader 拥有的全部 advice。
 *
 * 接入方式：
 * - 调用方在自己的 PluginDisableEvent 监听器里调用 [healByPlugin]
 * - 或在 Awake DISABLE 阶段调用 [healByClassLoader] 传入本插件 ClassLoader
 * - 或随 6.5 [PluginContext.close] 自动触发绑定清理
 *
 * incision 不直接订阅 Bukkit 事件，避免对 platform 模块的硬依赖。
 */
object AutoHealHandler {

    private val contextCleanupBound = ContextKey.of<Boolean>("incision:plugin-cleanup-bound")

    /**
     * 将 [PluginContext] 关闭事件绑定到对应插件 ClassLoader 的卸载清理（每个上下文幂等绑定一次）。
     * 若上下文已关闭，不会漏掉清理，立即执行一次幂等回收。
     */
    internal fun bindPluginContext(ctx: PluginContext?) {
        if (ctx == null) return
        val pluginCl = ctx.pluginClassLoader ?: return
        if (ctx.putIfAbsent(contextCleanupBound, true) != null) return
        ctx.registerCloseableOnce(contextCleanupBound) {
            healByClassLoader(pluginCl)
            GateBootstrapper.current()?.let { runCatching { it.healByClassLoader(pluginCl) } }
        }
    }

    /** 卸载某 ClassLoader 上注册的全部 advice，返回卸载条目数。 */
    fun healByClassLoader(cl: ClassLoader): Int {
        var n = 0
        // 复制以避免并发改动；仅卸载确属该 ClassLoader 的 Suture，避免误伤共用同一 target 的其他插件 Suture。
        val sutures = SurgeryRegistry.list().toList()
        for (s in sutures) {
            val ownedByCl = when (s) {
                is SutureImpl -> s.isOwnedBy(cl)
                else -> runCatching { s.holder.java.classLoader === cl }.getOrDefault(false)
            }
            if (ownedByCl) {
                val count = if (s is SutureImpl) s.entryCount else s.targets.size
                if (s.heal()) {
                    n += count
                }
            }
        }
        // 清扫直接注册到 TheatreDispatcher、运行时别名、通配条目与 bodies 缓存的残留。
        n += TheatreDispatcher.unregisterByClassLoader(cl)
        // 同步释放 BridgeClassLoader 上依赖该 ClassLoader 的 delegate 与 side-car bodies。
        BridgeClassLoader.INSTANCE.unregisterDelegate(cl)
        if (n > 0) Forensics.info("AutoHeal: classLoader=${cl} removed=$n advice")
        return n
    }

    /** 按插件名前缀卸载（id 以 plugin 包名为前缀）。 */
    fun healByPlugin(pluginPackagePrefix: String): Int {
        var n = 0
        val sutures = SurgeryRegistry.list().filter { it.id.startsWith(pluginPackagePrefix) }.toList()
        for (s in sutures) if (s.heal()) n++
        if (n > 0) Forensics.info("AutoHeal: pluginPrefix=$pluginPackagePrefix removed=$n suture")
        return n
    }
}

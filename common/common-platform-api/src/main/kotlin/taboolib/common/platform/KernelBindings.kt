package taboolib.common.platform

import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.kernel.KernelHostHandler

/**
 * 共享核全服单份绑定托管器（供 `@KernelScoped` 标注的 `@SubscribeEvent` 与 `@Schedule` 共用）。
 *
 * 向 [KernelHooks] 仅注册一个 [KernelHostHandler]，统一负责：
 * - 按唯一键去重，多插件启用时全服仅挂载 1 份；
 * - 动态加载新模块时若已有宿主立即挂载；
 * - 宿主卸载热重载时平滑交接至下一存活宿主；
 * - 最后一个存活插件卸载时统一注销并清理句柄。
 */
object KernelBindings {

    private const val HANDLER_ID = "taboolib:kernel-bindings"

    private val lock = Any()
    private val factories = LinkedHashMap<String, (PluginContext) -> AutoCloseable?>()
    private val activeHandles = LinkedHashMap<String, AutoCloseable>()
    private var mountedHost: PluginContext? = null

    private val hostHandler = object : KernelHostHandler {
        override fun id(): String {
            return HANDLER_ID
        }

        override fun onKernelStart(hostContext: PluginContext) {
            mountAll(hostContext)
        }

        override fun onHostHandoff(oldHost: PluginContext, newHost: PluginContext) {
            mountAll(newHost)
        }

        override fun onKernelStop(lastHost: PluginContext) {
            unmountAll()
        }
    }

    /**
     * 登记一项全服单份托管绑定。若 [key] 已登记则复用原定义；若当前已有活跃宿主则立即挂载。
     */
    fun register(key: String, mount: (PluginContext) -> AutoCloseable?) {
        val isNew: Boolean
        val immediateHost: PluginContext?
        synchronized(lock) {
            isNew = factories.putIfAbsent(key, mount) == null
            immediateHost = mountedHost
        }
        // KernelHooks 内部按 id() 幂等去重；若尚未注册（或经测试重置）且已有宿主，会同步回调 onKernelStart 完成挂载
        KernelHooks.registerKernelHandler(hostHandler)
        if (isNew && immediateHost != null && !immediateHost.isClosed) {
            mountSingle(key, mount, immediateHost)
        }
    }

    private fun mountAll(host: PluginContext) {
        val oldHandles: List<AutoCloseable>
        val snapshot: List<Pair<String, (PluginContext) -> AutoCloseable?>>
        synchronized(lock) {
            oldHandles = ArrayList(activeHandles.values)
            activeHandles.clear()
            mountedHost = host
            snapshot = factories.entries.map { it.key to it.value }
        }
        closeHandles(oldHandles)
        if (host.isClosed) {
            return
        }
        for ((key, factory) in snapshot) {
            mountSingle(key, factory, host)
        }
    }

    private fun mountSingle(key: String, factory: (PluginContext) -> AutoCloseable?, host: PluginContext) {
        synchronized(lock) {
            if (mountedHost !== host || activeHandles.containsKey(key) || host.isClosed) {
                return
            }
        }
        val handle = try {
            factory(host)
        } catch (ex: Throwable) {
            TabooLib.warning(ex, "KernelScoped 绑定挂载失败: {0}", key)
            null
        } ?: return

        var stale = false
        synchronized(lock) {
            if (mountedHost === host && !host.isClosed && !activeHandles.containsKey(key)) {
                activeHandles[key] = handle
            } else {
                stale = true
            }
        }
        if (stale) {
            runCatching { handle.close() }
        }
    }

    private fun unmountAll() {
        val oldHandles: List<AutoCloseable>
        synchronized(lock) {
            oldHandles = ArrayList(activeHandles.values)
            activeHandles.clear()
            mountedHost = null
        }
        closeHandles(oldHandles)
    }

    private fun closeHandles(handles: List<AutoCloseable>) {
        for (handle in handles) {
            runCatching { handle.close() }
        }
    }

    /** 仅供单测隔离清理使用。 */
    @JvmStatic
    fun resetForTesting() {
        val oldHandles: List<AutoCloseable>
        synchronized(lock) {
            oldHandles = ArrayList(activeHandles.values)
            activeHandles.clear()
            factories.clear()
            mountedHost = null
        }
        closeHandles(oldHandles)
    }
}

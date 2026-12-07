package taboolib.module.nms

import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.function.debug
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.kernel.KernelHostHandler
import taboolib.platform.BukkitPlatform

/**
 * 全服共享数据包调度器：
 * - 全服级：通过 {@link KernelHooks} 托管全服唯一的 {@link MeteorInjector} 主注入器，
 *   并在宿主插件卸载且仍有其他存活插件时通过 {@code onHostHandoff(oldHost, newHost)} 平滑迁移宿主；
 * - 插件级：同共享核插件直接通过带 Owner Capture 的 {@code InternalEventBus} 订阅发包事件。
 *
 * @author 坏黑
 * @since 2018-10-28 14:34
 */
@Awake
@PlatformSide(Platform.BUKKIT)
object ProtocolHandler {

    /**
     * 使用 MeteorInjector 作为 TabooLib 数据包实现。
     * 不再对外开放，因为随着版本更新，底层实现可能会变更，
     * 在这之前曾使用 TinyProtocol 和 LightInjector。
     *
     * 这类工具现均已停止维护，可能因服务端改动频繁维护成本极高。
     * 未来可能会选择使用 retrooper/packetevents，但它是个巨无霸。
     */
    @Volatile
    var instance: MeteorInjector? = null

    @Volatile
    var hostPluginId: String? = null
        private set

    /**
     * 当前插件是否已经注入数据包监听器
     */
    fun isInjected(): Boolean {
        return instance != null
    }

    /**
     * Kernel 级宿主交接处理器（支持单测与共享核 0->1 / 宿主交接 / 1->0 全生命周期）。
     */
    val kernelHostHandler: KernelHostHandler = object : KernelHostHandler {

        override fun id(): String = "taboolib.module.nms.ProtocolHandler"

        override fun onKernelStart(hostContext: PluginContext) {
            if (hostContext.isStopped || !isBukkitServerRunning) return
            startInjectorOnHost(hostContext)
        }

        override fun onHostHandoff(oldHost: PluginContext, newHost: PluginContext) {
            if (!isBukkitServerRunning) return
            val old = instance
            instance = null
            try {
                old?.close()
            } catch (_: Throwable) {
            }
            if (!newHost.isStopped && !newHost.isClosed) {
                startInjectorOnHost(newHost)
                debug("MeteorInjector host handed off from ${oldHost.pluginId} to ${newHost.pluginId}.")
            }
        }

        override fun onKernelStop(lastHost: PluginContext) {
            val old = instance
            instance = null
            hostPluginId = null
            try {
                old?.close()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 解析根宿主上下文（轻插件复用承载宿主插件的 Bukkit 句柄，全服唯一的 MeteorInjector 必须始终锚定在根宿主上）。
     */
    private fun resolveRootContext(ctx: PluginContext): PluginContext {
        var cur = ctx
        while (cur.parent != null) {
            cur = cur.parent!!
        }
        return cur
    }

    /**
     * 在指定宿主上下文上挂载全服唯一的 MeteorInjector（提取为独立方法供启动与宿主交接复用）。
     */
    internal fun startInjectorOnHost(hostContext: PluginContext) {
        val rootCtx = resolveRootContext(hostContext)
        val hostPlugin = BukkitPlatform.getNativePlugin(rootCtx)
        instance = MeteorInjector(hostPlugin)
        hostPluginId = rootCtx.pluginId
        debug("MeteorInjector 初始化完成 (host=${rootCtx.pluginId})。")
    }

    /**
     * 初始化 MeteorInjector（KERNEL 级全服注入器登记宿主交接）。
     */
    @Awake(LifeCycle.ENABLE)
    private fun onEnable() {
        val ctx = TabooLib.activeContext()
        if (ctx.isStopped || instance != null) {
            return
        }
        KernelHooks.registerKernelHandler(kernelHostHandler)
        if (instance == null) {
            startInjectorOnHost(resolveRootContext(ctx))
        }
    }

    /**
     * 卸载钩子：交由 KernelHooks 自动决定宿主交接或 1->0 停机。
     */
    @Awake(LifeCycle.DISABLE)
    private fun onDisable() {
        val ctx = TabooLib.activeContext()
        if (ctx.isStopped || ctx.isChild || !isBukkitServerRunning) {
            return
        }
        if (hostPluginId == ctx.pluginId && KernelHooks.activePluginCount() <= 1 && instance != null) {
            instance?.close()
            instance = null
            hostPluginId = null
        }
    }
}

package taboolib.common.platform

import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.platform.PlatformSession
import java.io.File
import java.net.JarURLConnection

/**
 * 跨平台共享运行时会话基础实现（统一驱动 CONST / INIT / LOAD / ENABLE / ACTIVE / DISABLE 与资源回收），
 * 供各平台 {@code PlatformProvider} 直接复用，消除重复生命周期样板。
 */
open class BasicPlatformSession(
    private val ctx: PluginContext,
    private val activeScheduler: (Runnable) -> Unit = { it.run() },
) : PlatformSession {

    init {
        if (ctx.jarFile == null) {
            ctx.nativePlugin?.let { resolveCodeSource(it) }?.let { ctx.jarFile(it) }
        }
        PluginBootstrap.registerCacheCleanup(ctx)
    }

    override fun getContext(): PluginContext {
        return ctx
    }

    override fun lifeCycle(stage: LifeCycle) {
        when (stage) {
            LifeCycle.CONST -> {
                PluginBootstrap.initContext(ctx)
                TabooLib.lifeCycle(LifeCycle.CONST, ctx)
            }
            LifeCycle.INIT -> {
                TabooLib.lifeCycle(LifeCycle.INIT, ctx)
            }
            LifeCycle.LOAD -> {
                TabooLib.lifeCycle(LifeCycle.LOAD, ctx)
                val plugin = Plugin.getInstance(ctx)
                if (plugin != null && !ctx.isStopped) {
                    ScopedContext.runWith(ctx) { plugin.onLoad() }
                }
            }
            LifeCycle.ENABLE -> {
                PlatformFactory.services(ctx)?.executor?.start()
                if (!ctx.isChild) {
                    KernelHooks.onPluginAttach(ctx)
                }
                TabooLib.lifeCycle(LifeCycle.ENABLE, ctx)
                val plugin = Plugin.getInstance(ctx)
                if (plugin != null && !ctx.isStopped) {
                    ScopedContext.runWith(ctx) { plugin.onEnable() }
                }
            }
            LifeCycle.ACTIVE -> {
                if (ctx.isStopped || ctx.isClosed) {
                    return
                }
                TabooLib.lifeCycle(LifeCycle.ACTIVE, ctx)
                val plugin = Plugin.getInstance(ctx)
                if (plugin != null && !ctx.isStopped) {
                    ScopedContext.runWith(ctx) { plugin.onActive() }
                }
                if (ctx.remove(RELOAD_PENDING) == true) notifyReload(ctx)
            }
            LifeCycle.RELOAD -> notifyReload(ctx)
            LifeCycle.DISABLE -> {
                use {
                    if (!ctx.isChild) {
                        KernelHooks.onPluginDisabling(ctx)
                    }
                    val plugin = Plugin.getInstance(ctx)
                    if (plugin != null && !ctx.isStopped) {
                        ScopedContext.runWith(ctx) { plugin.onDisable() }
                    }
                    TabooLib.lifeCycle(LifeCycle.DISABLE, ctx)
                    ScopedContext.runWith(ctx) {
                        PluginBootstrap.releaseAwoken(ctx)
                    }
                }
            }
            LifeCycle.NONE -> Unit
        }
    }

    override fun scheduleActive() {
        if (!ctx.isStopped && !ctx.isClosed) {
            activeScheduler(Runnable { lifeCycle(LifeCycle.ACTIVE) })
        }
    }

    override fun close() {
        val isChild = ctx.isChild
        ctx.use { ctx ->
            if (!isChild) {
                KernelHooks.onPluginDetach(ctx)
            }
        }
    }

    companion object {

        private val RELOAD_PENDING = ContextKey.of<Boolean>("Plugin.reloadPending")

        /** 热重载成功后通知新实例；平台延迟激活时在 onActive 返回后分发。 */
        fun notifyReload(ctx: PluginContext) {
            if (ctx.isStopped || ctx.isClosed) return
            if (ctx.currentLifeCycle < LifeCycle.ACTIVE) {
                ctx.putIfAbsent(RELOAD_PENDING, true)
                return
            }
            TabooLib.lifeCycle(LifeCycle.RELOAD, ctx)
            Plugin.getInstance(ctx)?.let { plugin ->
                if (!ctx.isStopped) ScopedContext.runWith(ctx) { plugin.onReload() }
            }
        }

        fun resolveCodeSource(nativePlugin: Any): File? {
            val loc = runCatching { nativePlugin.javaClass.protectionDomain?.codeSource?.location }.getOrNull() ?: return null
            return runCatching {
                val file = if ("jar" == loc.protocol) {
                    File((loc.openConnection() as JarURLConnection).jarFileURL.toURI())
                } else {
                    File(loc.toURI())
                }
                if (file.exists()) file else null
            }.getOrNull()
        }
    }
}

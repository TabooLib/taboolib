package taboolib.common.platform.function

import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import java.lang.invoke.MethodHandles

/**
 * 获取当前插件名称（按当前 PluginContext 路由，取消旧版 unsafeLazy 单例缓存）
 */
inline val pluginId: String
    get() = getPluginId(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

fun getPluginId(ctx: PluginContext): String {
    return getIoServiceOrNull(ctx)?.pluginId ?: ctx.pluginId
}

/**
 * 获取当前插件版本（按当前 PluginContext 路由）
 */
inline val pluginVersion: String
    get() = getPluginVersion(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

fun getPluginVersion(ctx: PluginContext): String {
    return getIoServiceOrNull(ctx)?.pluginVersion ?: ctx.pluginVersion
}

/**
 * 当前是否在主线程中运行
 */
inline val isPrimaryThread: Boolean
    get() = ioService.isPrimaryThread

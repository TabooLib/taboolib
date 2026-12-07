package taboolib.common.platform.function

import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformFactory
import taboolib.common.runtime.PluginContext
import java.lang.invoke.MethodHandles

/**
 * 当前运行平台
 */
val runningPlatform: Platform = Platform.CURRENT

/**
 * 停用插件
 */
@Suppress("NOTHING_TO_INLINE")
inline fun disablePlugin() {
    disablePlugin(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun disablePlugin(ctx: PluginContext) {
    TabooLib.setStopped(true, ctx)
}

/**
 * 推迟任务到指定生命周期下执行，如果生命周期已经过去则立即执行
 */
@Suppress("NOTHING_TO_INLINE")
inline fun registerLifeCycleTask(lifeCycle: LifeCycle = LifeCycle.ENABLE, priority: Int = 0, runnable: Runnable) {
    registerLifeCycleTask(lifeCycle, priority, runnable, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun registerLifeCycleTask(lifeCycle: LifeCycle = LifeCycle.ENABLE, priority: Int = 0, runnable: Runnable, ctx: PluginContext) {
    TabooLib.registerLifeCycleTask(lifeCycle, priority, runnable, ctx)
}

/**
 * 获取实现类
 */
inline fun <reified T> implementation(): T {
    return PlatformFactory.getAPI()
}

/**
 * 获取实现类（可能为空）
 */
inline fun <reified T> implementationOrNull(): T? {
    return PlatformFactory.getAPIOrNull()
}

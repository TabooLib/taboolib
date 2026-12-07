package taboolib.common.platform.function

import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.PluginContext
import java.lang.invoke.MethodHandles

/**
 * 动态读取当前 PluginContext 的 PlatformExecutor
 */
inline val executorService: PlatformExecutor
    get() = getExecutorService(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

fun getExecutorService(ctx: PluginContext): PlatformExecutor {
    return PlatformFactory.services(ctx)?.executor ?: PlatformFactory.getService(ctx)
}

/**
 * 释放在预备阶段的调度器计划
 */
@Suppress("NOTHING_TO_INLINE")
inline fun startExecutor() {
    startExecutor(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun startExecutor(ctx: PluginContext) {
    getExecutorService(ctx).start()
}

/**
 * 执行一个任务
 */
@Suppress("NOTHING_TO_INLINE")
inline fun runTask(executor: Runnable): PlatformExecutor.PlatformTask {
    return runTask(executor, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun runTask(executor: Runnable, ctx: PluginContext): PlatformExecutor.PlatformTask {
    return getExecutorService(ctx).submit(PlatformExecutor.PlatformRunnable(now = false, async = false, delay = 0, period = 0) { executor.run() })
}

/**
 * 注册一个调度器
 */
@JvmOverloads
@Suppress("NOTHING_TO_INLINE")
inline fun submit(
    now: Boolean = false,
    async: Boolean = false,
    delay: Long = 0,
    period: Long = 0,
    noinline executor: PlatformExecutor.PlatformTask.() -> Unit,
): PlatformExecutor.PlatformTask {
    return submit(now, async, delay, period, executor, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun submit(
    now: Boolean = false,
    async: Boolean = false,
    delay: Long = 0,
    period: Long = 0,
    executor: PlatformExecutor.PlatformTask.() -> Unit,
    ctx: PluginContext,
): PlatformExecutor.PlatformTask {
    return getExecutorService(ctx).submit(PlatformExecutor.PlatformRunnable(now, async, delay, period, executor))
}

/**
 * 注册一个异步执行的调度器
 */
@JvmOverloads
@Suppress("NOTHING_TO_INLINE")
inline fun submitAsync(
    now: Boolean = false,
    delay: Long = 0,
    period: Long = 0,
    noinline executor: PlatformExecutor.PlatformTask.() -> Unit,
): PlatformExecutor.PlatformTask {
    return submitAsync(now, delay, period, executor, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun submitAsync(
    now: Boolean = false,
    delay: Long = 0,
    period: Long = 0,
    executor: PlatformExecutor.PlatformTask.() -> Unit,
    ctx: PluginContext,
): PlatformExecutor.PlatformTask {
    return getExecutorService(ctx).submit(PlatformExecutor.PlatformRunnable(now, true, delay, period, executor))
}

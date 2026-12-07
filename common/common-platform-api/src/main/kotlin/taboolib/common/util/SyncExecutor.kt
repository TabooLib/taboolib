package taboolib.common.util

import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.PluginContext
import java.lang.invoke.MethodHandles
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val DEFAULT_SYNC_TIMEOUT_MS = 60_000L
private const val SYNC_POLL_INTERVAL_MS = 200L

@PublishedApi
internal fun <T> executeSync(ctx: PluginContext, inlineOnMain: Boolean, func: () -> T): T {
    val io = PlatformFactory.services(ctx)?.io ?: PlatformFactory.getService<PlatformIO>(ctx)
    if (io.isPrimaryThread) {
        if (inlineOnMain) {
            return func()
        }
        error("Cannot run sync task in main thread.")
    }
    if (ctx.isClosed || ctx.isStopped) {
        error("Cannot run sync task because plugin '${ctx.pluginId}' is stopped or closed.")
    }
    val future = CompletableFuture<T>()
    val task = submit(executor = {
        try {
            future.complete(func())
        } catch (ex: Throwable) {
            future.completeExceptionally(ex)
        }
    }, ctx = ctx)
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DEFAULT_SYNC_TIMEOUT_MS)
    while (true) {
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        if (remainingMs <= 0L) {
            task.cancel()
            error("Sync task timed out after ${DEFAULT_SYNC_TIMEOUT_MS}ms for plugin '${ctx.pluginId}'.")
        }
        val waitMs = minOf(SYNC_POLL_INTERVAL_MS, remainingMs)
        try {
            return future.get(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            if (ctx.isClosed || ctx.isStopped) {
                task.cancel()
                error("Plugin '${ctx.pluginId}' stopped or closed while waiting for sync task.")
            }
        } catch (ex: ExecutionException) {
            throw ex.cause ?: ex
        }
    }
}

/**
 * 在异步线程执行一个同步任务，并等待其完成
 *
 * @throws IllegalStateException 如果当前线程为主线程、插件已停用或等待超时
 * @return 任务返回值
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <T> sync(noinline func: () -> T): T {
    return executeSync(TabooLib.contextOf(MethodHandles.lookup().lookupClass()), inlineOnMain = false, func = func)
}

fun <T> sync(ctx: PluginContext, func: () -> T): T {
    return executeSync(ctx, inlineOnMain = false, func = func)
}

/**
 * 在异步线程执行一个同步任务，并等待其完成
 * 与 [sync] 不同，[runSync] 不会抛出异常，而是直接返回主线程执行
 *
 * @return 任务返回值
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <T> runSync(noinline func: () -> T): T {
    return executeSync(TabooLib.contextOf(MethodHandles.lookup().lookupClass()), inlineOnMain = true, func = func)
}

fun <T> runSync(ctx: PluginContext, func: () -> T): T {
    return executeSync(ctx, inlineOnMain = true, func = func)
}

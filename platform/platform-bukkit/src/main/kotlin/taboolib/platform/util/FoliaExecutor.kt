package taboolib.platform.util

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.entity.Entity
import org.bukkit.plugin.Plugin
import org.tabooproject.reflex.Reflex.Companion.invokeMethod
import taboolib.common.TabooLib
import taboolib.common.platform.function.submit as submitPlatform
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.ScopedContext
import taboolib.platform.BukkitExecutor
import taboolib.platform.BukkitPlatform
import taboolib.platform.Folia
import taboolib.platform.FoliaExecutor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.function.Consumer

// ============================================
// Location 扩展函数
// ============================================

/**
 * 在指定位置所属的 Folia 区域线程中执行回调并返回结果。
 */
fun <T> Location.callRegion(executor: () -> T): T {
    return callRegionTask(this, executor) { plugin, run, future ->
        val task = FoliaExecutor.REGION_SCHEDULER.run(plugin, this) { run.run() }
        if (task == null) {
            future.completeExceptionally(IllegalStateException("Region scheduler rejected task."))
        }
    }
}

/**
 * 在指定位置执行一个任务（支持 Folia 区域调度）
 *
 * @param executor 任务
 * @param useScheduler 在非 Folia 环境下是否使用调度器（默认 true）
 */
@JvmOverloads
fun Location.runTask(executor: Runnable, useScheduler: Boolean = true): PlatformExecutor.PlatformTask {
    return runPlatformTask(executor, useScheduler) { plugin, run ->
        // Folia 环境下，使用 RegionScheduler
        FoliaExecutor.REGION_SCHEDULER.run(plugin, this) { run.run() }
    }
}

private inline fun runPlatformTask(
    executor: Runnable,
    useScheduler: Boolean,
    schedule: (Plugin, Runnable) -> ScheduledTask?,
): PlatformExecutor.PlatformTask {
    val ctx = TabooLib.activeContext()
    // 如果不是 Folia 环境
    if (!Folia.isFolia) {
        return if (useScheduler) {
            submitPlatform(now = false, async = false, delay = 0, period = 0, executor = { executor.run() }, ctx = ctx)
        } else {
            ScopedContext.runWith(ctx, executor)
            BukkitExecutor.BukkitPlatformTask { }
        }
    }

    val scheduledTask = schedule(BukkitPlatform.getNativePlugin(ctx), Runnable { ScopedContext.runWith(ctx, executor) })
    return BukkitExecutor.BukkitPlatformTask { scheduledTask?.cancel() }
}

/**
 * 在指定位置注册一个调度器（支持 Folia 区域调度）
 *
 * @param now 是否立即执行
 * @param async 是否异步执行（如果为 true，将使用全局调度器）
 * @param delay 延迟执行时间（tick）
 * @param period 重复执行时间（tick）
 * @param useScheduler 在非 Folia 环境下是否使用调度器（默认 true）
 * @param executor 调度器具体行为
 */
@JvmOverloads
fun Location.submit(
    now: Boolean = false,
    async: Boolean = false,
    delay: Long = 0,
    period: Long = 0,
    useScheduler: Boolean = true,
    executor: PlatformExecutor.PlatformTask.() -> Unit,
): PlatformExecutor.PlatformTask {
    return submitRegionTask(now, async, delay, period, useScheduler, executor) { plugin, callback ->
        // Folia 环境下，使用 RegionScheduler 在指定位置执行
        val scheduler = FoliaExecutor.REGION_SCHEDULER
        when {
            period > 0 -> scheduler.runAtFixedRate(plugin, this, callback, delay.coerceAtLeast(1), period)
            delay > 0 -> scheduler.runDelayed(plugin, this, callback, delay)
            else -> scheduler.run(plugin, this, callback)
        }
    }
}

// ============================================
// Entity 扩展函数
// ============================================

/**
 * 在实体所属的 Folia 实体线程中执行回调并返回结果。
 */
fun <T> Entity.callRegion(executor: () -> T): T {
    return callRegionTask(this, executor) { plugin, run, future ->
        val task = FoliaExecutor.getEntityScheduler(this).run(plugin, { run.run() }, {
            future.completeExceptionally(IllegalStateException("Entity scheduler retired."))
        })
        if (task == null) {
            future.completeExceptionally(IllegalStateException("Entity scheduler rejected task."))
        }
    }
}

/**
 * 在实体所在位置执行一个任务（Folia 安全）
 *
 * @param executor 任务
 * @param useScheduler 在非 Folia 环境下是否使用调度器（默认 true）
 */
@JvmOverloads
fun Entity.runTask(executor: Runnable, useScheduler: Boolean = true): PlatformExecutor.PlatformTask {
    return runPlatformTask(executor, useScheduler) { plugin, run ->
        // Folia 环境下，使用 Entity Scheduler
        FoliaExecutor.getEntityScheduler(this).run(plugin, { run.run() }, null)
    }
}

/**
 * 在实体所在位置注册一个调度器（Folia 安全）
 *
 * @param now 是否立即执行
 * @param async 是否异步执行
 * @param delay 延迟执行时间（tick）
 * @param period 重复执行时间（tick）
 * @param useScheduler 在非 Folia 环境下是否使用调度器（默认 true）
 * @param executor 调度器具体行为
 */
@JvmOverloads
fun Entity.submit(
    now: Boolean = false,
    async: Boolean = false,
    delay: Long = 0,
    period: Long = 0,
    useScheduler: Boolean = true,
    executor: PlatformExecutor.PlatformTask.() -> Unit,
): PlatformExecutor.PlatformTask {
    return submitRegionTask(now, async, delay, period, useScheduler, executor) { plugin, callback ->
        // Folia 环境下，使用 Entity Scheduler
        val scheduler = FoliaExecutor.getEntityScheduler(this)
        when {
            period > 0 -> scheduler.runAtFixedRate(plugin, callback, null, delay.coerceAtLeast(1), period)
            delay > 0 -> scheduler.runDelayed(plugin, callback, null, delay)
            else -> scheduler.run(plugin, callback, null)
        }
    }
}

// ============================================
// Block 扩展函数
// ============================================

/**
 * 在方块所属的 Folia 区域线程中执行回调并返回结果。
 */
fun <T> Block.callRegion(executor: () -> T): T {
    return location.callRegion(executor)
}

/**
 * 在方块所在位置执行一个任务（Folia 安全）
 *
 * @param executor 任务
 * @param useScheduler 在非 Folia 环境下是否使用调度器（默认 true）
 */
@JvmOverloads
fun Block.runTask(executor: Runnable, useScheduler: Boolean = true): PlatformExecutor.PlatformTask {
    return location.runTask(executor, useScheduler)
}

/**
 * 在方块所在位置注册一个调度器（Folia 安全）
 *
 * @param now 是否立即执行
 * @param async 是否异步执行
 * @param delay 延迟执行时间（tick）
 * @param period 重复执行时间（tick）
 * @param useScheduler 在非 Folia 环境下是否使用调度器（默认 true）
 * @param executor 调度器具体行为
 */
@JvmOverloads
fun Block.submit(
    now: Boolean = false,
    async: Boolean = false,
    delay: Long = 0,
    period: Long = 0,
    useScheduler: Boolean = true,
    executor: PlatformExecutor.PlatformTask.() -> Unit,
): PlatformExecutor.PlatformTask {
    return location.submit(now, async, delay, period, useScheduler, executor)
}

// ============================================
// Chunk 扩展函数
// ============================================

/**
 * 在区块中心所属的 Folia 区域线程中执行回调并返回结果。
 */
fun <T> Chunk.callRegion(executor: () -> T): T {
    return centerLocation().callRegion(executor)
}

/**
 * 在区块中心位置执行一个任务（Folia 安全）
 *
 * @param executor 任务
 * @param useScheduler 在非 Folia 环境下是否使用调度器（默认 true）
 */
@JvmOverloads
fun Chunk.runTask(executor: Runnable, useScheduler: Boolean = true): PlatformExecutor.PlatformTask {
    val location = centerLocation()
    return location.runTask(executor, useScheduler)
}

/**
 * 在区块中心位置注册一个调度器（Folia 安全）
 *
 * @param now 是否立即执行
 * @param async 是否异步执行
 * @param delay 延迟执行时间（tick）
 * @param period 重复执行时间（tick）
 * @param useScheduler 在非 Folia 环境下是否使用调度器（默认 true）
 * @param executor 调度器具体行为
 */
@JvmOverloads
fun Chunk.submit(
    now: Boolean = false,
    async: Boolean = false,
    delay: Long = 0,
    period: Long = 0,
    useScheduler: Boolean = true,
    executor: PlatformExecutor.PlatformTask.() -> Unit,
): PlatformExecutor.PlatformTask {
    val location = centerLocation()
    return location.submit(now, async, delay, period, useScheduler, executor)
}

// ============================================
// World 扩展函数（坐标）
// ============================================

/**
 * 在指定世界坐标所属的 Folia 区域线程中执行回调并返回结果。
 */
fun <T> World.callRegion(x: Double, z: Double, executor: () -> T): T {
    return Location(this, x, 64.0, z).callRegion(executor)
}

/**
 * 在指定世界方块坐标所属的 Folia 区域线程中执行回调并返回结果。
 */
fun <T> World.callRegion(x: Int, y: Int, z: Int, executor: () -> T): T {
    return Location(this, x.toDouble(), y.toDouble(), z.toDouble()).callRegion(executor)
}

/**
 * 在指定世界坐标执行一个任务（Folia 安全）
 *
 * @param x X 坐标
 * @param z Z 坐标
 * @param executor 任务
 * @param useScheduler 在非 Folia 环境下是否使用调度器（默认 true）
 */
@JvmOverloads
fun World.runTask(x: Double, z: Double, executor: Runnable, useScheduler: Boolean = true): PlatformExecutor.PlatformTask {
    val location = Location(this, x, 64.0, z)
    return location.runTask(executor, useScheduler)
}

/**
 * 在指定世界坐标注册一个调度器（Folia 安全）
 *
 * @param x X 坐标
 * @param z Z 坐标
 * @param now 是否立即执行
 * @param async 是否异步执行
 * @param delay 延迟执行时间（tick）
 * @param period 重复执行时间（tick）
 * @param useScheduler 在非 Folia 环境下是否使用调度器（默认 true）
 * @param executor 调度器具体行为
 */
@JvmOverloads
fun World.submit(
    x: Double,
    z: Double,
    now: Boolean = false,
    async: Boolean = false,
    delay: Long = 0,
    period: Long = 0,
    useScheduler: Boolean = true,
    executor: PlatformExecutor.PlatformTask.() -> Unit,
): PlatformExecutor.PlatformTask {
    val location = Location(this, x, 64.0, z)
    return location.submit(now, async, delay, period, useScheduler, executor)
}

private fun Chunk.centerLocation(): Location {
    return Location(world, (x shl 4) + 8.0, 64.0, (z shl 4) + 8.0)
}

private fun submitRegionTask(
    now: Boolean,
    async: Boolean,
    delay: Long,
    period: Long,
    useScheduler: Boolean,
    executor: PlatformExecutor.PlatformTask.() -> Unit,
    schedule: (Plugin, Consumer<ScheduledTask>) -> ScheduledTask?,
): PlatformExecutor.PlatformTask {
    val ctx = TabooLib.activeContext()
    // 异步任务或非 Folia 环境下需要调度的任务使用平台调度器
    if (async || (!Folia.isFolia && useScheduler)) {
        return submitPlatform(now, async, delay, period, executor, ctx)
    }
    if (now || !Folia.isFolia) {
        val task = BukkitExecutor.BukkitPlatformTask { }
        ScopedContext.runWith(ctx) { executor(task) }
        return task
    }
    // 延迟或定时执行
    val scheduledTask = schedule(BukkitPlatform.getNativePlugin(ctx), Consumer { task ->
        val platformTask = BukkitExecutor.BukkitPlatformTask { task.cancel() }
        ScopedContext.runWith(ctx) { executor(platformTask) }
    })
    return BukkitExecutor.BukkitPlatformTask { scheduledTask?.cancel() }
}

private fun <T> callRegionTask(
    target: Any,
    executor: () -> T,
    schedule: (Plugin, Runnable, CompletableFuture<T>) -> Unit,
): T {
    if (isOwnedByCurrentRegion(target)) {
        return executor()
    }
    val ctx = TabooLib.activeContext()
    val future = CompletableFuture<T>()
    schedule(BukkitPlatform.getNativePlugin(ctx), Runnable {
        future.completeWith { ScopedContext.callWith(ctx) { executor() } }
    }, future)
    return future.awaitResult()
}

private fun isOwnedByCurrentRegion(target: Any): Boolean {
    if (!Folia.isFolia) {
        return true
    }
    return kotlin.runCatching {
        Bukkit::class.java.invokeMethod<Boolean>("isOwnedByCurrentRegion", target, isStatic = true, remap = false) ?: true
    }.getOrDefault(true)
}

private fun <T> CompletableFuture<T>.completeWith(executor: () -> T) {
    try {
        complete(executor())
    } catch (throwable: Throwable) {
        completeExceptionally(throwable)
    }
}

private fun <T> CompletableFuture<T>.awaitResult(timeoutMillis: Long = 30_000L): T {
    try {
        return get(timeoutMillis, TimeUnit.MILLISECONDS)
    } catch (exception: TimeoutException) {
        cancel(false)
        throw IllegalStateException("Timed out waiting for Folia region task after ${timeoutMillis}ms", exception)
    } catch (exception: InterruptedException) {
        Thread.currentThread().interrupt()
        throw RuntimeException(exception)
    } catch (exception: ExecutionException) {
        val cause = exception.cause
        if (cause is RuntimeException) {
            throw cause
        }
        if (cause is Error) {
            throw cause
        }
        throw RuntimeException(cause)
    }
}

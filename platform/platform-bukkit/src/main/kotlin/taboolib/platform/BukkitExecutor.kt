package taboolib.platform

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import org.bukkit.plugin.Plugin
import org.bukkit.scheduler.BukkitRunnable
import taboolib.boot.Environment
import taboolib.common.TabooLib
import taboolib.common.platform.function.getPluginId
import taboolib.common.platform.service.CleanupFailures
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformTaskQueue
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.io.Closeable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TabooLib
 * taboolib.platform.BukkitExecutor
 *
 * 6.5.0 改造要点：
 * - 显式绑定 {@link PluginContext} 与原生 Bukkit {@link Plugin}（支持零 L2 符号引导壳）；
 * - 异步/延迟/周期回调执行时自动通过 {@link ScopedContext#runWith} 传播当前插件上下文；
 * - 使用统一的 {@code PlatformTaskQueue} 协调 PENDING -> STARTED -> CLOSED 状态转移与排队队列，
 *   配合单任务 {@code scheduleLock} 消除 submit/start 丢任务及 submit/close 取消竞态窗口；
 * - 在 {@link #close()}（插件卸载）时取消全部未启动与运行中任务，并关闭 bStats 调度线程。
 *
 * @author sky
 * @since 2021/6/15 11:17 下午
 */
class BukkitExecutor(private val context: PluginContext) : PlatformExecutor, AutoCloseable {

    private val queue = PlatformTaskQueue<RunningTask>(context, ::launchTask, RunningTask::cancelScheduled)
    private val stateLock = Any()

    internal val taskCount: Int
        get() = queue.size

    constructor() : this(TabooLib.activeContext())

    private var metrics: BukkitMetrics? = null

    init {
        context.registerCloseableOnce(BukkitExecutor::class.java, this)
    }

    val nativePlugin: Plugin
        get() = BukkitPlatform.getNativePlugin(context)

    val plugin: Plugin
        get() = BukkitPlatform.getNativePlugin(context)

    override fun start() {
        val ctx = context
        if (!queue.start()) return
        // 启动插件统计（子模块由宿主插件统一上报，跳过重复 bStats；构造后在 stateLock 下检查是否已关闭，避免卸载并发泄漏）
        if (!ctx.isChild) {
            runCatching {
                if (queue.isClosed) {
                    return@runCatching
                }
                val targetPlugin = nativePlugin
                val resolvedPluginId = getPluginId(ctx)
                val m = BukkitMetrics(targetPlugin, "TabooLib-6", 21108, Environment.version())
                m.addCustomChart(BukkitMetrics.SimplePie("project") { resolvedPluginId })
                m.addCustomChart(BukkitMetrics.SimplePie("kotlin_version") { KotlinVersion.CURRENT.toString() })
                m.addCustomChart(BukkitMetrics.SimplePie("taboolib_version") { Environment.version() })
                var shouldShutdown = false
                synchronized(stateLock) {
                    if (queue.isClosed) {
                        shouldShutdown = true
                    } else {
                        metrics = m
                    }
                }
                if (shouldShutdown) {
                    m.shutdown()
                }
            }
        }
    }

    override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
        if (queue.isClosed || context.isClosed) {
            return RunningTask.NOOP
        }
        val ctx = context
        val ownerPlugin = try {
            BukkitPlatform.getNativePlugin(ctx)
        } catch (ex: IllegalStateException) {
            if (queue.isClosed || ctx.isClosed) {
                return RunningTask.NOOP
            }
            throw ex
        }
        val task = createRunningTask(runnable, ctx, ownerPlugin)
        task.onComplete = { queue.complete(task) }
        queue.submit(task)
        return task.handle
    }

    private fun launchTask(task: RunningTask) {
        val runnable = task.runnable
        if (runnable.now) task.execute() else task.startScheduled(runnable.async, runnable.delay, runnable.period)
    }

    override fun close() {
        val failures = CleanupFailures()
        failures.attempt { queue.close() }
        val metricsToClose = synchronized(stateLock) {
            val current = metrics
            metrics = null
            current
        }
        failures.attempt { metricsToClose?.shutdown() }
        failures.throwIfFailed()
    }

    @JvmOverloads
    fun createRunningTask(
        runnable: PlatformExecutor.PlatformRunnable,
        ctx: PluginContext = context,
        ownerPlugin: Plugin = BukkitPlatform.getNativePlugin(ctx),
    ): RunningTask {
        return if (Folia.isFolia) {
            FoliaRunningTask(runnable, ctx, ownerPlugin)
        } else {
            BukkitRunningTask(runnable, ctx, ownerPlugin)
        }
    }

    abstract class RunningTask @JvmOverloads constructor(
        val runnable: PlatformExecutor.PlatformRunnable,
        val ctx: PluginContext = TabooLib.activeContext(),
    ) {

        private val scheduleLock = Any()
        private val cancelled = AtomicBoolean(false)
        private var scheduled = false
        internal val handle = BukkitPlatformTask { cancelScheduled() }

        companion object {
            internal val NOOP = BukkitPlatformTask { }
        }

        @Volatile
        internal var onComplete: (() -> Unit)? = null

        /** 运行 */
        abstract fun execute()

        /** 运行 */
        abstract fun execute(async: Boolean, delay: Long, period: Long)

        /** 取消底层已调度的原生任务 */
        protected abstract fun cancelUnderlying()

        /** 获取跨平台接口 */
        abstract fun platformTask(): PlatformExecutor.PlatformTask

        /**
         * 原子调度入口：与 {@link #cancelScheduled()} 共享 {@code scheduleLock}，
         * 保证关闭线程与调度线程无论以何种先后顺序交错，任务要么放弃调度，要么调度后立刻被取消。
         */
        internal fun startScheduled(async: Boolean, delay: Long, period: Long): Boolean {
            synchronized(scheduleLock) {
                if (cancelled.get()) {
                    onComplete?.invoke()
                    return false
                }
                try {
                    execute(async, delay, period)
                } catch (t: Throwable) {
                    onComplete?.invoke()
                    throw t
                }
                if (cancelled.get()) {
                    cancelUnderlying()
                    return false
                }
                scheduled = true
                return true
            }
        }

        internal fun cancelScheduled() {
            val shouldCancelUnderlying: Boolean
            synchronized(scheduleLock) {
                if (!cancelled.compareAndSet(false, true)) return
                shouldCancelUnderlying = scheduled
            }
            try {
                if (shouldCancelUnderlying) cancelUnderlying()
            } finally {
                onComplete?.invoke()
            }
        }

        protected fun invokeInContext(taskHandle: PlatformExecutor.PlatformTask, isRepeating: Boolean) {
            if (cancelled.get() || ctx.isClosed) {
                if (!isRepeating) {
                    onComplete?.invoke()
                }
                return
            }
            val previous = ScopedContext.push(ctx)
            try {
                runnable.executor(taskHandle)
            } finally {
                ScopedContext.pop(previous)
                if (!isRepeating) {
                    onComplete?.invoke()
                }
            }
        }
    }

    class BukkitRunningTask @JvmOverloads constructor(
        runnable: PlatformExecutor.PlatformRunnable,
        ctx: PluginContext = TabooLib.activeContext(),
        private val ownerPlugin: Plugin = BukkitPlatform.getNativePlugin(ctx),
    ) : RunningTask(runnable, ctx) {

        private val repeating: Boolean
            get() = runnable.period >= 1

        val instance = object : BukkitRunnable() {

            override fun run() {
                invokeInContext(handle, repeating)
            }
        }

        override fun execute() {
            invokeInContext(NOOP, false)
        }

        override fun execute(async: Boolean, delay: Long, period: Long) {
            if (async) {
                if (period < 1) {
                    instance.runTaskLaterAsynchronously(ownerPlugin, delay)
                } else {
                    instance.runTaskTimerAsynchronously(ownerPlugin, delay, period)
                }
            } else {
                if (period < 1) {
                    instance.runTaskLater(ownerPlugin, delay)
                } else {
                    instance.runTaskTimer(ownerPlugin, delay, period)
                }
            }
        }

        override fun cancelUnderlying() {
            instance.cancel()
        }

        override fun platformTask(): PlatformExecutor.PlatformTask {
            return handle
        }
    }

    class FoliaRunningTask @JvmOverloads constructor(
        runnable: PlatformExecutor.PlatformRunnable,
        ctx: PluginContext = TabooLib.activeContext(),
        private val ownerPlugin: Plugin = BukkitPlatform.getNativePlugin(ctx),
    ) : RunningTask(runnable, ctx) {

        @Volatile
        var scheduledTask: ScheduledTask? = null

        override fun execute() {
            invokeInContext(NOOP, false)
        }

        override fun execute(async: Boolean, delay: Long, period: Long) {
            val repeating = period >= 1
            scheduledTask = if (async) {
                if (period < 1) {
                    if (delay < 1) {
                        FoliaExecutor.ASYNC_SCHEDULER.runNow(ownerPlugin) {
                            invokeInContext(handle, false)
                        }
                    } else {
                        FoliaExecutor.ASYNC_SCHEDULER.runDelayed(ownerPlugin, {
                            invokeInContext(handle, false)
                        }, delay.coerceAtLeast(1) * 50, TimeUnit.MILLISECONDS)
                    }
                } else {
                    FoliaExecutor.ASYNC_SCHEDULER.runAtFixedRate(ownerPlugin, {
                        invokeInContext(handle, repeating)
                    }, delay.coerceAtLeast(1) * 50, period * 50, TimeUnit.MILLISECONDS)
                }
            } else {
                if (period < 1) {
                    // Delay ticks may not be <= 0, 蠢
                    if (delay < 1) {
                        FoliaExecutor.GLOBAL_REGION_SCHEDULER.run(ownerPlugin) {
                            invokeInContext(handle, false)
                        }
                    } else {
                        FoliaExecutor.GLOBAL_REGION_SCHEDULER.runDelayed(ownerPlugin, {
                            invokeInContext(handle, false)
                        }, delay.coerceAtLeast(1))
                    }
                } else {
                    FoliaExecutor.GLOBAL_REGION_SCHEDULER.runAtFixedRate(ownerPlugin, {
                        invokeInContext(handle, repeating)
                    }, delay.coerceAtLeast(1), period)
                }
            }
        }

        override fun cancelUnderlying() {
            scheduledTask?.cancel()
        }

        override fun platformTask(): PlatformExecutor.PlatformTask {
            return handle
        }
    }

    class BukkitPlatformTask(val runnable: Closeable) : PlatformExecutor.PlatformTask {

        override fun cancel() {
            runnable.close()
        }
    }
}

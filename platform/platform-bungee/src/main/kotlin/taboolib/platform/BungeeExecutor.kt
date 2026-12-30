package taboolib.platform

import net.md_5.bungee.api.plugin.Plugin
import net.md_5.bungee.api.scheduler.ScheduledTask
import taboolib.common.TabooLib
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformScheduledTask
import taboolib.common.platform.service.PlatformTaskQueue
import taboolib.common.runtime.PluginContext
import java.io.Closeable
import java.util.concurrent.TimeUnit

/**
 * TabooLib
 * taboolib.platform.BungeeExecutor
 */
class BungeeExecutor(private val context: PluginContext) : PlatformExecutor, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val queue = PlatformTaskQueue<BungeeRunningTask>(context, ::launch, BungeeRunningTask::cancel)

    internal val taskCount: Int
        get() = queue.size

    init {
        context.registerCloseableOnce(BungeeExecutor::class.java, this)
    }

    val plugin: Plugin
        get() = BungeeRuntime.nativePlugin(context)

    override fun start() {
        queue.start()
    }

    override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
        val task = BungeeRunningTask(this, runnable, context)
        queue.submit(task)
        return task.platformTask()
    }

    private fun launch(task: BungeeRunningTask) {
        if (task.runnable.now) task.executeNow() else schedule(task, task.runnable)
    }

    fun execute(bungeeRunningTask: BungeeRunningTask, runnable: PlatformExecutor.PlatformRunnable): ScheduledTask? {
        return queue.schedule(bungeeRunningTask) { schedule(bungeeRunningTask, runnable) }
    }

    private fun schedule(task: BungeeRunningTask, runnable: PlatformExecutor.PlatformRunnable): ScheduledTask? {
        if (task.isCancelled() || queue.isClosed) {
            task.cancel()
            queue.complete(task)
            return null
        }
        val ctx = task.ctx
        val owner = BungeeRuntime.nativePlugin(ctx)
        val scheduler = BungeeRuntime.proxyServer(ctx).scheduler
        val body = if (runnable.async && (runnable.delay > 0 || runnable.period > 0)) {
            Runnable {
                if (!queue.isClosed && !task.isCancelled()) {
                    try {
                        scheduler.runAsync(owner, task)
                    } catch (failure: Throwable) {
                        task.cancel()
                        throw failure
                    }
                }
            }
        } else task
        val scheduled = when {
            runnable.period > 0 -> scheduler.schedule(owner, body, runnable.delay * 50L, runnable.period * 50L, TimeUnit.MILLISECONDS)
            runnable.delay > 0 -> scheduler.schedule(owner, body, runnable.delay * 50L, TimeUnit.MILLISECONDS)
            runnable.async -> scheduler.runAsync(owner, body)
            else -> scheduler.schedule(owner, body, 0, TimeUnit.MILLISECONDS)
        }
        task.attachScheduled(scheduled)
        return scheduled
    }

    override fun close() = queue.close()

    class BungeeRunningTask(
        val executor: BungeeExecutor,
        val runnable: PlatformExecutor.PlatformRunnable,
        val ctx: PluginContext,
    ) : PlatformScheduledTask<ScheduledTask>(ctx, runnable) {

        private val handle = BungeePlatformTask { cancel() }

        var scheduledTask: ScheduledTask?
            get() = nativeHandle
            set(value) { nativeHandle = value }

        fun attachScheduled(task: ScheduledTask) = attach(task)

        fun execute() {
            executor.execute(this, runnable)
        }

        fun cancelTask() = cancel()

        override fun platformTask(): PlatformExecutor.PlatformTask = handle

        override fun cancelNative(handle: ScheduledTask) {
            handle.cancel()
        }

        override fun release() = executor.queue.complete(this)
    }

    class BungeePlatformTask(val runnable: Closeable) : PlatformExecutor.PlatformTask {

        override fun cancel() {
            runnable.close()
        }
    }
}

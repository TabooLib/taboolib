package taboolib.platform

import net.afyer.afybroker.server.plugin.Plugin
import net.afyer.afybroker.server.scheduler.ScheduledTask
import taboolib.common.TabooLib
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformScheduledTask
import taboolib.common.platform.service.PlatformTaskQueue
import taboolib.common.runtime.PluginContext
import java.io.Closeable
import java.util.concurrent.TimeUnit

/**
 * TabooLib
 * taboolib.platform.AfyBrokerExecutor
 */
class AfyBrokerExecutor(private val context: PluginContext) : PlatformExecutor, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val queue = PlatformTaskQueue<AfyBrokerRunningTask>(context, ::launch, AfyBrokerRunningTask::cancel)

    internal val taskCount: Int
        get() = queue.size

    init {
        context.registerCloseableOnce(AfyBrokerExecutor::class.java, this)
    }

    val plugin: Plugin
        get() = AfyBrokerRuntime.nativePlugin(context)

    override fun start() {
        queue.start()
    }

    override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
        val task = AfyBrokerRunningTask(this, runnable, context)
        queue.submit(task)
        return task.platformTask()
    }

    private fun launch(task: AfyBrokerRunningTask) {
        if (task.runnable.now) task.executeNow() else schedule(task, task.runnable)
    }

    fun execute(runningTask: AfyBrokerRunningTask, runnable: PlatformExecutor.PlatformRunnable): ScheduledTask? {
        return queue.schedule(runningTask) { schedule(runningTask, runnable) }
    }

    private fun schedule(task: AfyBrokerRunningTask, runnable: PlatformExecutor.PlatformRunnable): ScheduledTask? {
        if (task.isCancelled() || queue.isClosed) {
            task.cancel()
            queue.complete(task)
            return null
        }
        val ctx = task.ctx
        val owner = AfyBrokerRuntime.nativePlugin(ctx)
        val scheduler = AfyBrokerRuntime.brokerServer(ctx).scheduler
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

    class AfyBrokerRunningTask(
        val executor: AfyBrokerExecutor,
        val runnable: PlatformExecutor.PlatformRunnable,
        val ctx: PluginContext,
    ) : PlatformScheduledTask<ScheduledTask>(ctx, runnable) {

        private val handle = BrokerPlatformTask { cancel() }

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

    class BrokerPlatformTask(val runnable: Closeable) : PlatformExecutor.PlatformTask {

        override fun cancel() {
            runnable.close()
        }
    }
}

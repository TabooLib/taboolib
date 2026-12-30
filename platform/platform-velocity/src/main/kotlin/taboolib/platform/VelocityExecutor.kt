package taboolib.platform

import com.velocitypowered.api.scheduler.ScheduledTask
import taboolib.common.TabooLib
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformScheduledTask
import taboolib.common.platform.service.PlatformTaskQueue
import taboolib.common.runtime.PluginContext
import java.io.Closeable
import java.util.concurrent.TimeUnit

/**
 * TabooLib
 * taboolib.platform.VelocityExecutor
 */
class VelocityExecutor(private val context: PluginContext) : PlatformExecutor, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val queue = PlatformTaskQueue<VelocityRunningTask>(context, ::launch, VelocityRunningTask::cancel)

    internal val taskCount: Int
        get() = queue.size

    init {
        context.registerCloseableOnce(VelocityExecutor::class.java, this)
    }

    override fun start() {
        queue.start()
    }

    override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
        val task = VelocityRunningTask(this, runnable, context)
        queue.submit(task)
        return task.platformTask()
    }

    private fun launch(task: VelocityRunningTask) {
        if (task.runnable.now) task.executeNow() else schedule(task, task.runnable)
    }

    fun execute(velocityRunningTask: VelocityRunningTask, runnable: PlatformExecutor.PlatformRunnable): ScheduledTask? {
        return queue.schedule(velocityRunningTask) { schedule(velocityRunningTask, runnable) }
    }

    private fun schedule(task: VelocityRunningTask, runnable: PlatformExecutor.PlatformRunnable): ScheduledTask? {
        if (task.isCancelled() || queue.isClosed) {
            task.cancel()
            queue.complete(task)
            return null
        }
        val ctx = task.ctx
        val owner = VelocityRuntime.nativePlugin(ctx)
        val scheduler = VelocityRuntime.host(ctx).server.scheduler
        val builder = scheduler.buildTask(owner, task)
        if (runnable.delay > 0) builder.delay(runnable.delay * 50L, TimeUnit.MILLISECONDS)
        if (runnable.period > 0) builder.repeat(runnable.period * 50L, TimeUnit.MILLISECONDS)
        val scheduled = builder.schedule()
        task.attachScheduled(scheduled)
        return scheduled
    }

    override fun close() = queue.close()

    class VelocityRunningTask(
        val executor: VelocityExecutor,
        val runnable: PlatformExecutor.PlatformRunnable,
        val ctx: PluginContext,
    ) : PlatformScheduledTask<ScheduledTask>(ctx, runnable) {

        private val handle = VelocityPlatformTask { cancel() }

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

    class VelocityPlatformTask(val runnable: Closeable) : PlatformExecutor.PlatformTask {

        override fun cancel() {
            runnable.close()
        }
    }
}

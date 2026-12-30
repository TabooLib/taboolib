package taboolib.platform

import taboolib.common.TabooLib
import taboolib.common.platform.service.CleanupFailures
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformScheduledTask
import taboolib.common.platform.service.PlatformTaskQueue
import taboolib.common.runtime.PluginContext
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

/**
 * TabooLib
 * taboolib.platform.AppExecutor
 *
 * @author CziSKY
 * @since 2021/6/16 0:43
 */
class AppExecutor(private val context: PluginContext) : PlatformExecutor, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val threadId = AtomicInteger(0)
    private val executor = ScheduledThreadPoolExecutor(16, ThreadFactory { r ->
        Thread(r, "taboolib-app-exec-${threadId.incrementAndGet()}").apply { isDaemon = true }
    }).apply { removeOnCancelPolicy = true }

    private val queue = PlatformTaskQueue<AppPlatformTask>(context, ::launch, AppPlatformTask::cancel, started = true)

    internal val taskCount: Int
        get() = queue.size

    init {
        context.registerCloseableOnce(AppExecutor::class.java, this)
    }

    override fun start() {
    }

    override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
        val task = AppPlatformTask(this, runnable)
        queue.submit(task)
        return task
    }

    private fun launch(task: AppPlatformTask) {
        if (task.runnable.now) task.executeNow() else task.startScheduled()
    }

    override fun close() {
        val failures = CleanupFailures()
        failures.attempt { queue.close() }
        failures.attempt { executor.shutdownNow() }
        failures.throwIfFailed()
    }

    class AppPlatformTask(
        private val owner: AppExecutor,
        internal val runnable: PlatformExecutor.PlatformRunnable,
    ) : PlatformScheduledTask<Future<*>>(owner.context, runnable) {

        fun startScheduled() {
            if (isCancelled() || owner.queue.isClosed) return
            val body = Runnable {
                try {
                    run()
                } catch (failure: Throwable) {
                    // ScheduledThreadPoolExecutor 在周期回调抛错后停止重调度，失败仅存入 Future。
                    cancel()
                    Logger.getLogger("TabooLib").log(Level.SEVERE, "Task failed: ${owner.context.pluginId}", failure)
                    throw failure
                }
            }
            val delay = runnable.delay * 50L
            val future = if (runnable.period > 0) {
                owner.executor.scheduleAtFixedRate(body, delay, runnable.period * 50L, TimeUnit.MILLISECONDS)
            } else {
                owner.executor.schedule(body, delay, TimeUnit.MILLISECONDS)
            }
            attach(future)
        }

        override fun cancelNative(handle: Future<*>) {
            handle.cancel(false)
        }

        override fun release() = owner.queue.complete(this)
    }
}

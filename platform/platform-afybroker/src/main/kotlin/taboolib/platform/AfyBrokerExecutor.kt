package taboolib.platform

import net.afyer.afybroker.server.plugin.Plugin
import net.afyer.afybroker.server.scheduler.ScheduledTask
import taboolib.common.TabooLib
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TabooLib
 * taboolib.platform.AfyBrokerExecutor
 */
class AfyBrokerExecutor(private val context: PluginContext) : PlatformExecutor, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val stateLock = Any()
    private val pendingTasks = ArrayList<AfyBrokerRunningTask>()
    private val activeTasks = ConcurrentHashMap.newKeySet<AfyBrokerRunningTask>()

    @Volatile
    private var started = false

    @Volatile
    private var closed = false

    init {
        context.registerCloseableOnce(AfyBrokerExecutor::class.java, this)
    }

    val plugin: Plugin
        get() = AfyBrokerRuntime.nativePlugin(context)

    override fun start() {
        val toRun: List<AfyBrokerRunningTask>
        synchronized(stateLock) {
            if (closed || started) {
                return
            }
            started = true
            toRun = ArrayList(pendingTasks)
            pendingTasks.clear()
        }
        for (task in toRun) {
            if (closed) break
            if (task.runnable.now) {
                task.executeNow()
            } else {
                task.execute()
            }
        }
    }

    fun execute(runningTask: AfyBrokerRunningTask, runnable: PlatformExecutor.PlatformRunnable): ScheduledTask? {
        val ctx = runningTask.ctx
        val owner = AfyBrokerRuntime.nativePlugin(ctx)
        val scheduler = AfyBrokerRuntime.brokerServer(ctx).scheduler
        val repeating = runnable.period > 0
        if (!trackTask(runningTask)) {
            return null
        }
        val runBody: () -> Unit = {
            try {
                if (!closed && !ctx.isClosed && !runningTask.isCancelled()) {
                    ScopedContext.runWith(ctx) {
                        runnable.executor(runningTask.platformTask())
                    }
                }
            } finally {
                if (!repeating || runningTask.isCancelled()) {
                    activeTasks.remove(runningTask)
                }
            }
        }
        val scheduled = when {
            runnable.period > 0 -> if (runnable.async) {
                scheduler.schedule(owner, {
                    if (!closed && !ctx.isClosed && !runningTask.isCancelled()) {
                        scheduler.runAsync(owner, runBody)
                    }
                }, runnable.delay * 50L, runnable.period * 50L, TimeUnit.MILLISECONDS)
            } else {
                scheduler.schedule(owner, runBody, runnable.delay * 50L, runnable.period * 50L, TimeUnit.MILLISECONDS)
            }

            runnable.delay > 0 -> if (runnable.async) {
                scheduler.schedule(owner, {
                    if (!closed && !ctx.isClosed && !runningTask.isCancelled()) {
                        scheduler.runAsync(owner, runBody)
                    }
                }, runnable.delay * 50L, TimeUnit.MILLISECONDS)
            } else {
                scheduler.schedule(owner, runBody, runnable.delay * 50L, TimeUnit.MILLISECONDS)
            }

            else -> if (runnable.async) {
                scheduler.runAsync(owner, runBody)
            } else {
                scheduler.schedule(owner, runBody, 0L, TimeUnit.MILLISECONDS)
            }
        }
        runningTask.attachScheduled(scheduled)
        return scheduled
    }

    private fun trackTask(task: AfyBrokerRunningTask): Boolean {
        if (closed || task.isCancelled()) {
            return false
        }
        activeTasks.add(task)
        if (closed || task.isCancelled()) {
            activeTasks.remove(task)
            return false
        }
        return true
    }

    class AfyBrokerRunningTask(
        val executor: AfyBrokerExecutor,
        val runnable: PlatformExecutor.PlatformRunnable,
        val ctx: PluginContext,
    ) {
        private val taskLock = Any()
        private val cancelled = AtomicBoolean(false)

        @Volatile
        var scheduledTask: ScheduledTask? = null

        fun isCancelled(): Boolean {
            return cancelled.get()
        }

        fun attachScheduled(task: ScheduledTask) {
            var cancelNow = false
            synchronized(taskLock) {
                scheduledTask = task
                if (cancelled.get() || executor.closed) {
                    cancelNow = true
                }
            }
            if (cancelNow) {
                executor.activeTasks.remove(this)
                runCatching { task.cancel() }
            }
        }

        fun executeNow() {
            if (!executor.closed && !ctx.isClosed && !cancelled.get()) {
                ScopedContext.runWith(ctx) {
                    runnable.executor(BrokerPlatformTask { })
                }
            }
        }

        fun execute() {
            executor.execute(this, runnable)
        }

        fun cancelTask() {
            val toCancel: ScheduledTask?
            synchronized(taskLock) {
                cancelled.set(true)
                toCancel = scheduledTask
                scheduledTask = null
            }
            executor.activeTasks.remove(this)
            toCancel?.let { runCatching { it.cancel() } }
        }

        fun platformTask(): PlatformExecutor.PlatformTask {
            return BrokerPlatformTask {
                cancelTask()
            }
        }
    }

    override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
        val ctx = context
        val task = AfyBrokerRunningTask(this, runnable, ctx)
        val runImmediately: Boolean
        synchronized(stateLock) {
            if (closed || ctx.isClosed) {
                return BrokerPlatformTask { }
            }
            runImmediately = started
            if (!runImmediately) {
                pendingTasks += task
            }
        }
        return if (runImmediately) {
            if (runnable.now) {
                task.executeNow()
                BrokerPlatformTask { }
            } else {
                task.execute()
                task.platformTask()
            }
        } else {
            BrokerPlatformTask {
                synchronized(stateLock) {
                    pendingTasks -= task
                }
                if (!runnable.now) {
                    task.cancelTask()
                }
            }
        }
    }

    override fun close() {
        synchronized(stateLock) {
            if (closed) {
                return
            }
            closed = true
            pendingTasks.clear()
        }
        val snapshot = ArrayList(activeTasks)
        activeTasks.clear()
        for (task in snapshot) {
            runCatching { task.cancelTask() }
        }
    }

    class BrokerPlatformTask(val runnable: Closeable) : PlatformExecutor.PlatformTask {

        override fun cancel() {
            runnable.close()
        }
    }
}

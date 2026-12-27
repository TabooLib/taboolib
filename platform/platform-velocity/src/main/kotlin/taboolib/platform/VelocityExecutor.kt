package taboolib.platform

import com.velocitypowered.api.scheduler.ScheduledTask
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
 * taboolib.platform.VelocityExecutor
 */
class VelocityExecutor(private val context: PluginContext) : PlatformExecutor, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val stateLock = Any()
    private val pendingTasks = ArrayList<VelocityRunningTask>()
    private val activeTasks = ConcurrentHashMap.newKeySet<VelocityRunningTask>()

    @Volatile
    private var started = false

    @Volatile
    private var closed = false

    init {
        context.registerCloseableOnce(VelocityExecutor::class.java, this)
    }

    override fun start() {
        val toRun: List<VelocityRunningTask>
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

    fun execute(velocityRunningTask: VelocityRunningTask, runnable: PlatformExecutor.PlatformRunnable): ScheduledTask? {
        val ctx = velocityRunningTask.ctx
        val owner = VelocityRuntime.nativePlugin(ctx)
        val scheduler = VelocityRuntime.host(ctx).server.scheduler
        val repeating = runnable.period > 0
        if (!trackTask(velocityRunningTask)) {
            return null
        }
        val builder = scheduler.buildTask(owner, Runnable {
            try {
                if (!closed && !ctx.isClosed && !velocityRunningTask.isCancelled()) {
                    ScopedContext.runWith(ctx) {
                        runnable.executor(velocityRunningTask.platformTask())
                    }
                }
            } finally {
                if (!repeating || velocityRunningTask.isCancelled()) {
                    activeTasks.remove(velocityRunningTask)
                }
            }
        })
        if (runnable.delay > 0) {
            builder.delay(runnable.delay * 50, TimeUnit.MILLISECONDS)
        }
        if (runnable.period > 0) {
            builder.repeat(runnable.period * 50, TimeUnit.MILLISECONDS)
        }
        val scheduled = builder.schedule()
        velocityRunningTask.attachScheduled(scheduled)
        return scheduled
    }

    private fun trackTask(task: VelocityRunningTask): Boolean {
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

    class VelocityRunningTask(
        val executor: VelocityExecutor,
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
                    runnable.executor(VelocityPlatformTask { })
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
            return VelocityPlatformTask {
                cancelTask()
            }
        }
    }

    override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
        val ctx = context
        val task = VelocityRunningTask(this, runnable, ctx)
        val runImmediately: Boolean
        synchronized(stateLock) {
            if (closed || ctx.isClosed) {
                return VelocityPlatformTask { }
            }
            runImmediately = started
            if (!runImmediately) {
                pendingTasks += task
            }
        }
        return if (runImmediately) {
            if (runnable.now) {
                task.executeNow()
                VelocityPlatformTask { }
            } else {
                task.execute()
                task.platformTask()
            }
        } else {
            VelocityPlatformTask {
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

    class VelocityPlatformTask(val runnable: Closeable) : PlatformExecutor.PlatformTask {

        override fun cancel() {
            runnable.close()
        }
    }
}

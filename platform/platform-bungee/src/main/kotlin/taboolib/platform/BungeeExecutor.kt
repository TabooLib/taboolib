package taboolib.platform

import net.md_5.bungee.api.plugin.Plugin
import net.md_5.bungee.api.scheduler.ScheduledTask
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
 * taboolib.platform.BungeeExecutor
 */
class BungeeExecutor(private val context: PluginContext) : PlatformExecutor, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val stateLock = Any()
    private val pendingTasks = ArrayList<BungeeRunningTask>()
    private val activeTasks = ConcurrentHashMap.newKeySet<BungeeRunningTask>()

    @Volatile
    private var started = false

    @Volatile
    private var closed = false

    init {
        context.registerCloseableOnce(BungeeExecutor::class.java, this)
    }

    val plugin: Plugin
        get() = BungeeRuntime.nativePlugin(context)

    override fun start() {
        val toRun: List<BungeeRunningTask>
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

    fun execute(bungeeRunningTask: BungeeRunningTask, runnable: PlatformExecutor.PlatformRunnable): ScheduledTask? {
        val ctx = bungeeRunningTask.ctx
        val owner = BungeeRuntime.nativePlugin(ctx)
        val scheduler = BungeeRuntime.proxyServer(ctx).scheduler
        val repeating = runnable.period > 0
        if (!trackTask(bungeeRunningTask)) {
            return null
        }
        val runBody: () -> Unit = {
            try {
                if (!closed && !ctx.isClosed && !bungeeRunningTask.isCancelled()) {
                    ScopedContext.runWith(ctx) {
                        runnable.executor(bungeeRunningTask.platformTask())
                    }
                }
            } finally {
                if (!repeating || bungeeRunningTask.isCancelled()) {
                    activeTasks.remove(bungeeRunningTask)
                }
            }
        }
        val scheduled = when {
            runnable.period > 0 -> if (runnable.async) {
                scheduler.schedule(owner, {
                    if (!closed && !ctx.isClosed && !bungeeRunningTask.isCancelled()) {
                        scheduler.runAsync(owner, runBody)
                    }
                }, runnable.delay * 50, runnable.period * 50, TimeUnit.MILLISECONDS)
            } else {
                scheduler.schedule(owner, runBody, runnable.delay * 50, runnable.period * 50, TimeUnit.MILLISECONDS)
            }

            runnable.delay > 0 -> if (runnable.async) {
                scheduler.schedule(owner, {
                    if (!closed && !ctx.isClosed && !bungeeRunningTask.isCancelled()) {
                        scheduler.runAsync(owner, runBody)
                    }
                }, runnable.delay * 50, TimeUnit.MILLISECONDS)
            } else {
                scheduler.schedule(owner, runBody, runnable.delay * 50, TimeUnit.MILLISECONDS)
            }

            else -> if (runnable.async) {
                scheduler.runAsync(owner, runBody)
            } else {
                scheduler.schedule(owner, runBody, 0, TimeUnit.MILLISECONDS)
            }
        }
        bungeeRunningTask.attachScheduled(scheduled)
        return scheduled
    }

    private fun trackTask(task: BungeeRunningTask): Boolean {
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

    class BungeeRunningTask(
        val executor: BungeeExecutor,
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
                    runnable.executor(BungeePlatformTask { })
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
            return BungeePlatformTask {
                cancelTask()
            }
        }
    }

    override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
        val ctx = context
        val task = BungeeRunningTask(this, runnable, ctx)
        val runImmediately: Boolean
        synchronized(stateLock) {
            if (closed || ctx.isClosed) {
                return BungeePlatformTask { }
            }
            runImmediately = started
            if (!runImmediately) {
                pendingTasks += task
            }
        }
        return if (runImmediately) {
            if (runnable.now) {
                task.executeNow()
                BungeePlatformTask { }
            } else {
                task.execute()
                task.platformTask()
            }
        } else {
            BungeePlatformTask {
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

    class BungeePlatformTask(val runnable: Closeable) : PlatformExecutor.PlatformTask {

        override fun cancel() {
            runnable.close()
        }
    }
}

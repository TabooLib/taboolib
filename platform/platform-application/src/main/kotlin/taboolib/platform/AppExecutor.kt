package taboolib.platform

import taboolib.common.TabooLib
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * TabooLib
 * taboolib.platform.AppExecutor
 *
 * @author CziSKY
 * @since 2021/6/16 0:43
 */
class AppExecutor(private val context: PluginContext) : PlatformExecutor, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val tasks = ConcurrentHashMap.newKeySet<AppPlatformTask>()
    private val threadId = AtomicInteger(0)
    private val executor = Executors.newScheduledThreadPool(16, ThreadFactory { r ->
        Thread(r, "taboolib-app-exec-${threadId.incrementAndGet()}").apply { isDaemon = true }
    })

    @Volatile
    private var closed = false

    init {
        context.registerCloseableOnce(AppExecutor::class.java, this)
    }

    override fun start() {
    }

    override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
        val task = AppPlatformTask(this, runnable)
        if (closed || context.isClosed) {
            task.cancel()
            return task
        }
        tasks.add(task)
        if (closed || context.isClosed) {
            tasks.remove(task)
            task.cancel()
            return task
        }
        if (runnable.now) {
            task.executeNow()
        } else {
            task.startScheduled()
        }
        return task
    }

    override fun close() {
        if (closed) {
            return
        }
        closed = true
        val snapshot = ArrayList(tasks)
        tasks.clear()
        snapshot.forEach { it.cancel() }
        executor.shutdownNow()
    }

    class AppPlatformTask(
        private val owner: AppExecutor,
        private val runnable: PlatformExecutor.PlatformRunnable,
    ) : PlatformExecutor.PlatformTask {

        private val scheduleLock = Any()
        private val cancelled = AtomicBoolean(false)
        private var scheduledFuture: Future<*>? = null
        private val repeating: Boolean
            get() = runnable.period > 0

        fun executeNow() {
            try {
                invokeInContext()
            } finally {
                owner.tasks.remove(this)
            }
        }

        fun startScheduled() {
            synchronized(scheduleLock) {
                if (cancelled.get() || owner.closed || owner.context.isClosed) {
                    owner.tasks.remove(this)
                    return
                }
                val future = when {
                    runnable.period > 0 -> {
                        owner.executor.scheduleAtFixedRate({ invokeInContext() }, runnable.delay * 50L, runnable.period * 50L, TimeUnit.MILLISECONDS)
                    }
                    runnable.delay > 0 -> {
                        owner.executor.schedule({ invokeInContext() }, runnable.delay * 50L, TimeUnit.MILLISECONDS)
                    }
                    else -> {
                        owner.executor.submit { invokeInContext() }
                    }
                }
                scheduledFuture = future
                if (cancelled.get()) {
                    future.cancel(false)
                    owner.tasks.remove(this)
                }
            }
        }

        private fun invokeInContext() {
            if (cancelled.get() || owner.closed || owner.context.isClosed) {
                if (!repeating) {
                    owner.tasks.remove(this)
                }
                return
            }
            try {
                ScopedContext.runWith(owner.context) {
                    runnable.executor(this)
                }
            } finally {
                if (!repeating || cancelled.get()) {
                    owner.tasks.remove(this)
                }
            }
        }

        override fun cancel() {
            val futureToCancel: Future<*>?
            synchronized(scheduleLock) {
                cancelled.set(true)
                futureToCancel = scheduledFuture
                scheduledFuture = null
            }
            owner.tasks.remove(this)
            futureToCancel?.cancel(false)
        }
    }
}
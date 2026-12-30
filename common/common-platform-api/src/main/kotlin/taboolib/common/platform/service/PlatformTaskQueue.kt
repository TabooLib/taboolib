package taboolib.common.platform.service

import taboolib.common.runtime.PluginContext

/** 同一张有序表管理待启动和已启动任务。原生调度和取消始终在表锁外执行。 */
class PlatformTaskQueue<T : Any>(
    private val context: PluginContext,
    private val launch: (T) -> Unit,
    private val cancel: (T) -> Unit,
    started: Boolean = false,
) : AutoCloseable {

    /** true 表示等待 start，直接调度的兼容入口可能先于平台启动。 */
    private val tasks = LinkedHashMap<T, Boolean>()
    private var started = started

    @Volatile
    private var closed = false

    val isClosed: Boolean
        get() = closed || context.isClosed

    val size: Int
        get() = synchronized(tasks) { tasks.size }

    fun submit(task: T) {
        val accepted = synchronized(tasks) {
            if (!isClosed) {
                check(tasks.putIfAbsent(task, !started) == null) { "Task is already registered" }
                if (!started) return
                true
            } else false
        }
        if (accepted) dispatch(task) else cancel(task)
    }

    /** 兼容平台公开的直接调度入口，绕过启动队列时仍纳入关闭范围。 */
    fun <H> schedule(task: T, action: () -> H): H? {
        synchronized(tasks) {
            if (isClosed) return null
            check(tasks.putIfAbsent(task, false) == null) { "Task is already registered" }
        }
        return guarded(task, action)
    }

    fun start(): Boolean {
        val queued = synchronized(tasks) {
            if (started || isClosed) return false
            started = true
            val pending = ArrayList<T>()
            for (entry in tasks.entries) {
                if (entry.value) {
                    entry.setValue(false)
                    pending.add(entry.key)
                }
            }
            pending
        }
        try {
            for (task in queued) dispatch(task)
        } catch (failure: Throwable) {
            try {
                close()
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
        return true
    }

    private fun dispatch(task: T) {
        guarded(task) {
            if (isClosed) cancel(task) else launch(task)
        }
    }

    private inline fun <R> guarded(task: T, action: () -> R): R {
        try {
            return action()
        } catch (failure: Throwable) {
            complete(task)
            try {
                cancel(task)
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    fun complete(task: T) {
        synchronized(tasks) { tasks.remove(task) }
    }

    override fun close() {
        val snapshot = synchronized(tasks) {
            if (closed) return
            closed = true
            val remaining = tasks.keys.toList()
            tasks.clear()
            remaining
        }
        val failures = CleanupFailures()
        for (task in snapshot) failures.attempt { cancel(task) }
        failures.throwIfFailed()
    }
}

package taboolib.common.platform.service

import taboolib.common.runtime.PluginContext

/** 原生注册可能回调插件代码，不能持表锁调用。关闭和注册交错时由注册线程回滚。 */
class PlatformListenerRegistry<T : Any>(
    private val context: PluginContext,
    private val unregisterNative: (T) -> Unit,
) : AutoCloseable {

    private val listeners = LinkedHashSet<T>()

    @Volatile
    private var closed = false

    val isClosed: Boolean
        get() = closed || context.isClosed

    val size: Int
        get() = synchronized(listeners) { listeners.size }

    fun register(listener: T, registerNative: () -> Unit) {
        if (isClosed) return
        try {
            registerNative()
        } catch (failure: Throwable) {
            try {
                unregisterNative(listener)
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
        synchronized(listeners) {
            if (!isClosed) {
                listeners.add(listener)
                return
            }
        }
        unregisterNative(listener)
    }

    fun unregister(listener: T) {
        if (!synchronized(listeners) { listeners.remove(listener) }) return
        try {
            unregisterNative(listener)
        } catch (failure: Throwable) {
            synchronized(listeners) {
                if (!closed) listeners.add(listener)
            }
            throw failure
        }
    }

    override fun close() {
        val snapshot = synchronized(listeners) {
            if (closed) return
            closed = true
            val remaining = listeners.toList()
            listeners.clear()
            remaining
        }
        val failures = CleanupFailures()
        for (listener in snapshot) failures.attempt { unregisterNative(listener) }
        failures.throwIfFailed()
    }
}

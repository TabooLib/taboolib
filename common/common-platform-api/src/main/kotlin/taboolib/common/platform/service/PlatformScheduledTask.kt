package taboolib.common.platform.service

import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext

/** 原生调度器可能在返回句柄之前执行回调或收到取消请求。句柄迟到时由发布方负责取消。 */
abstract class PlatformScheduledTask<H : Any>(
    private val context: PluginContext,
    private val action: PlatformExecutor.PlatformRunnable,
) : Runnable, PlatformExecutor.PlatformTask {

    private val lock = Any()

    @Volatile
    private var cancelled = false

    @Volatile
    protected var nativeHandle: H? = null

    protected abstract fun release()

    protected abstract fun cancelNative(handle: H)

    open fun platformTask(): PlatformExecutor.PlatformTask = this

    fun isCancelled(): Boolean = cancelled

    protected fun attach(handle: H) {
        synchronized(lock) {
            if (!cancelled && !context.isClosed) {
                nativeHandle = handle
                return
            }
        }
        cancelNative(handle)
    }

    fun executeNow() = invoke(false)

    final override fun run() = invoke(action.period > 0)

    private fun invoke(repeating: Boolean) {
        if (cancelled || context.isClosed) return
        val previous = ScopedContext.push(context)
        try {
            action.executor(platformTask())
        } finally {
            ScopedContext.pop(previous)
            if (!repeating) release()
        }
    }

    final override fun cancel() {
        val handle = synchronized(lock) {
            if (cancelled) return
            cancelled = true
            val current = nativeHandle
            nativeHandle = null
            current
        }
        try {
            if (handle != null) cancelNative(handle)
        } finally {
            release()
        }
    }
}

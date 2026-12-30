package taboolib.common.event

import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

/**
 * TabooLib
 * taboolib.common.event.InternalEventBus
 *
 * @author 坏黑
 * @since 2024/1/26 15:27
 */
interface InternalEventBus {

    /** 判断一个事件是否被监听 */
    fun isListening(cls: Class<*>): Boolean

    /** 唤起事件 */
    fun <T : InternalEvent> call(event: T)

    /** 监听事件 */
    fun <T : InternalEvent> listen(cls: Class<T>, priority: Int, ignoreCancelled: Boolean, listener: (event: T) -> Unit): InternalListener

    enum class FailurePolicy {
        FAIL_FAST, CONTINUE, CANCEL_AND_STOP
    }

    companion object {

        /** 显式绑定资源所有者，默认保留异常向调用方传播的契约。 */
        fun <T : InternalEvent> listen(
            owner: PluginContext,
            cls: Class<T>,
            priority: Int = 0,
            ignoreCancelled: Boolean = false,
            failurePolicy: FailurePolicy = FailurePolicy.FAIL_FAST,
            listener: (T) -> Unit,
        ): InternalListener {
            check(!owner.isClosed) { "Closed listener owner: ${owner.pluginId}" }
            require(failurePolicy != FailurePolicy.CANCEL_AND_STOP || CancelableInternalEvent::class.java.isAssignableFrom(cls))
            val previous = ScopedContext.push(owner)
            try {
                return impl.listen(cls, priority, ignoreCancelled, object : OwnedCallback<T>(failurePolicy) {
                    override fun invoke(event: T) = listener(event)
                })
            } finally {
                ScopedContext.pop(previous)
            }
        }

        private abstract class OwnedCallback<T>(val policy: FailurePolicy) : (T) -> Unit

        fun listenerCount(owner: PluginContext): Int? = (impl as? DefaultBus)?.count(owner)

        /** 判断一个事件是否被监听 */
        fun isListening(cls: Class<*>): Boolean {
            return impl.isListening(cls)
        }

        /** 唤起事件 */
        fun <T : InternalEvent> call(event: T) {
            impl.call(event)
        }

        /** 监听事件 */
        fun <T : InternalEvent> listen(cls: Class<T>, priority: Int = 0, ignoreCancelled: Boolean = false, listener: (event: T) -> Unit): InternalListener {
            return impl.listen(cls, priority, ignoreCancelled, listener)
        }

        /** 监听事件 */
        inline fun <reified T : InternalEvent> listen(priority: Int = 0, ignoreCancelled: Boolean = false, noinline listener: (event: T) -> Unit): InternalListener {
            return impl.listen(T::class.java, priority, ignoreCancelled, listener)
        }

        /** 默认实现 */
        var impl: InternalEventBus = DefaultBus()

        private class DefaultBus : InternalEventBus {

            /** 写入时按优先级发布不可变快照，同优先级保留注册顺序。 */
            private val registeredListeners = ConcurrentHashMap<Class<*>, Array<RegisteredListener>>()

            fun count(owner: PluginContext): Int = registeredListeners.values.sumOf { bucket ->
                bucket.count { it.owner === owner }
            }

            override fun isListening(cls: Class<*>): Boolean {
                return registeredListeners.containsKey(cls)
            }

            override fun <T : InternalEvent> call(event: T) {
                val snapshot = registeredListeners[event.javaClass] ?: return
                for (listener in snapshot) {
                    // 如果事件可取消 & 事件已被取消 & 监听器忽略取消事件
                    if (event is CancelableInternalEvent && event.isCancelled && listener.ignoreCancelled) {
                        continue
                    }
                    // 运行函数
                    try {
                        listener.invoke(event)
                    } catch (failure: Exception) {
                        val policy = (listener.listener as? OwnedCallback<*>)?.policy ?: FailurePolicy.FAIL_FAST
                        if (policy == FailurePolicy.FAIL_FAST) throw failure
                        Logger.getLogger("TabooLib").log(Level.SEVERE, "${listener.owner?.pluginId} ${event.javaClass.name} $policy", failure)
                        if (policy == FailurePolicy.CANCEL_AND_STOP) {
                            (event as CancelableInternalEvent).isCancelled = true
                            return
                        }
                    }
                }
            }

            @Suppress("UNCHECKED_CAST")
            override fun <T : InternalEvent> listen(cls: Class<T>, priority: Int, ignoreCancelled: Boolean, listener: (event: T) -> Unit): InternalListener {
                val owner = ScopedContext.currentOrNull()
                val registeredListener = RegisteredListener(cls, priority, ignoreCancelled, owner, listener as (Any) -> Unit)
                registeredListeners.compute(cls) { _, current ->
                    if (current == null) arrayOf(registeredListener)
                    else (current + registeredListener).apply { sortBy { it.priority } }
                }
                val registration = owner?.registerCloseable { registeredListener.cancel() }
                registeredListener.attachRegistration(registration)
                return registeredListener
            }

            /** 已注册的监听器（捕获所属 PluginContext，卸载时自动注销，触发时传播宿主上下文） */
            inner class RegisteredListener(
                val cls: Class<*>,
                val priority: Int,
                val ignoreCancelled: Boolean,
                val owner: PluginContext?,
                val listener: (event: Any) -> Unit
            ) : InternalListener {

                @Volatile
                private var cancelled = false

                @Volatile
                private var closeRegistration: AutoCloseable? = null

                fun attachRegistration(registration: AutoCloseable?) {
                    if (registration == null) {
                        return
                    }
                    if (cancelled) {
                        registration.close()
                        return
                    }
                    closeRegistration = registration
                    if (cancelled) {
                        closeRegistration = null
                        registration.close()
                    }
                }

                override fun cancel() {
                    cancelled = true
                    val registration = closeRegistration
                    closeRegistration = null
                    registration?.close()
                    // 与注册按事件类型互斥，最后一个监听器注销时释放事件类及其插件加载器。
                    registeredListeners.computeIfPresent(cls) { _, current ->
                        current.filterNot { it === this }.takeIf { it.isNotEmpty() }?.toTypedArray()
                    }
                }

                fun invoke(event: Any) {
                    if (owner != null) {
                        if (owner.isClosed) {
                            cancel()
                            return
                        }
                        val previous = ScopedContext.push(owner)
                        try {
                            listener(event)
                        } finally {
                            ScopedContext.pop(previous)
                        }
                    } else {
                        listener(event)
                    }
                }
            }
        }
    }
}
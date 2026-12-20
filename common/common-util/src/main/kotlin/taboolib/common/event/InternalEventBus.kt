package taboolib.common.event

import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.CopyOnWriteArrayList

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

    companion object {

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
        var impl = object : InternalEventBus {

            /** 已注册的监听器 */
            val registeredListeners = ConcurrentHashMap<Class<*>, MutableMap<Int, MutableList<RegisteredListener>>>()

            override fun isListening(cls: Class<*>): Boolean {
                return registeredListeners[cls]?.values?.any { it.isNotEmpty() } == true
            }

            override fun <T : InternalEvent> call(event: T) {
                registeredListeners[event.javaClass]?.entries?.flatMap { it.value }?.forEach { listener ->
                    // 如果事件可取消 & 事件已被取消 & 监听器忽略取消事件
                    if (event is CancelableInternalEvent && event.isCancelled && listener.ignoreCancelled) {
                        return@forEach
                    }
                    // 运行函数
                    listener.invoke(event)
                }
            }

            @Suppress("UNCHECKED_CAST")
            override fun <T : InternalEvent> listen(cls: Class<T>, priority: Int, ignoreCancelled: Boolean, listener: (event: T) -> Unit): InternalListener {
                val owner = ScopedContext.currentOrNull()
                val registeredListener = RegisteredListener(cls, priority, ignoreCancelled, owner, listener as (Any) -> Unit)
                registeredListeners.compute(cls) { _, current ->
                    val priorities = current ?: ConcurrentSkipListMap()
                    priorities.getOrPut(priority) { CopyOnWriteArrayList() }.add(registeredListener)
                    priorities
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
                    registeredListeners.computeIfPresent(cls) { _, priorities ->
                        val listeners = priorities[priority]
                        if (listeners != null && listeners.remove(this) && listeners.isEmpty()) {
                            priorities.remove(priority)
                        }
                        priorities.takeUnless { it.isEmpty() }
                    }
                }

                fun invoke(event: Any) {
                    if (owner != null) {
                        if (owner.isClosed) {
                            cancel()
                            return
                        }
                        ScopedContext.runWith(owner) { listener(event) }
                    } else {
                        listener(event)
                    }
                }
            }
        }
    }
}
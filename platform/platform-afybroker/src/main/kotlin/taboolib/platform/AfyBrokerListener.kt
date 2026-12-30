package taboolib.platform

import net.afyer.afybroker.server.plugin.EventBus
import net.afyer.afybroker.server.plugin.Listener
import net.afyer.afybroker.server.plugin.Plugin
import org.tabooproject.reflex.Reflex.Companion.getProperty
import org.tabooproject.reflex.Reflex.Companion.invokeMethod
import taboolib.common.TabooLib
import taboolib.common.platform.event.EventPriority
import taboolib.common.platform.event.ProxyListener
import taboolib.common.platform.service.PlatformListener
import taboolib.common.platform.service.PlatformListenerRegistry
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.lang.reflect.Method

/**
 * TabooLib
 * taboolib.platform.AfyBrokerListener
 */
class AfyBrokerListener(private val context: PluginContext) : PlatformListener, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val registry = PlatformListenerRegistry<AfyBrokerListener>(context, ::unregisterInternal)

    internal val listenerCount: Int
        get() = registry.size

    init {
        context.registerCloseableOnce(AfyBrokerListener::class.java, this)
    }

    val plugin: Plugin
        get() = AfyBrokerRuntime.nativePlugin(context)

    private fun resolveEventBus(ctx: PluginContext): EventBus {
        return AfyBrokerRuntime.brokerServer(ctx).pluginManager.getProperty<EventBus>("eventBus")!!
    }

    @Suppress("UNCHECKED_CAST")
    private fun resolveByListenerAndPriority(bus: EventBus): MutableMap<Class<*>, MutableMap<Byte, MutableMap<Any, Array<Method>>>> {
        return bus.getProperty<MutableMap<Class<*>, MutableMap<Byte, MutableMap<Any, Array<Method>>>>>("byListenerAndPriority")!!
    }

    override fun <T> registerListener(event: Class<T>, priority: EventPriority, ignoreCancelled: Boolean, func: (T) -> Unit): ProxyListener {
        return registerListener(event, priority.level, ignoreCancelled, func)
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> registerListener(event: Class<T>, level: Int, ignoreCancelled: Boolean, func: (T) -> Unit): ProxyListener {
        val ctx = context
        val listener = AfyBrokerListener(event, level, ctx) { ev ->
            if (!registry.isClosed) {
                val previous = ScopedContext.push(ctx)
                try {
                    func(ev as T)
                } finally {
                    ScopedContext.pop(previous)
                }
            }
        }
        registry.register(listener) {
            val bus = resolveEventBus(ctx)
            synchronized(bus) {
                val map = resolveByListenerAndPriority(bus)
                val prioritiesMap = map.computeIfAbsent(event) { HashMap() }
                val currentPriorityMap = prioritiesMap.computeIfAbsent(level.toByte()) { HashMap() }
                currentPriorityMap[listener] = arrayOf(AfyBrokerListener.handleMethod)
                bus.invokeMethod<Void>("bakeHandlers", event)
            }
        }
        return listener
    }

    override fun unregisterListener(proxyListener: ProxyListener) {
        if (proxyListener is AfyBrokerListener) registry.unregister(proxyListener)
    }

    override fun close() = registry.close()

    private fun unregisterInternal(listener: AfyBrokerListener) {
        val bus = resolveEventBus(listener.ctx)
        synchronized(bus) {
            val map = resolveByListenerAndPriority(bus)
            val priority = map[listener.cls] ?: return
            val listenerMap = priority[listener.level.toByte()] ?: return
            if (listenerMap.remove(listener) != null) {
                if (listenerMap.isEmpty()) priority.remove(listener.level.toByte())
                if (priority.isEmpty()) map.remove(listener.cls)
                bus.invokeMethod<Void>("bakeHandlers", listener.cls)
            }
        }
    }

    class AfyBrokerListener(
        val cls: Class<*>,
        val level: Int,
        val ctx: PluginContext,
        val consumer: (Any) -> Unit,
    ) : Listener, ProxyListener {

        fun handle(event: Any) {
            if (cls.isAssignableFrom(event.javaClass)) {
                consumer(event)
            }
        }

        companion object {

            val handleMethod: Method = AfyBrokerListener::class.java.getDeclaredMethod("handle", Any::class.java).also {
                it.isAccessible = true
            }
        }
    }
}

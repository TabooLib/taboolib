package taboolib.platform

import com.velocitypowered.api.event.EventHandler
import taboolib.common.TabooLib
import taboolib.common.platform.event.EventPriority
import taboolib.common.platform.event.PostOrder
import taboolib.common.platform.event.ProxyListener
import taboolib.common.platform.service.PlatformListener
import taboolib.common.platform.service.PlatformListenerRegistry
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext

/**
 * TabooLib
 * taboolib.platform.VelocityListener
 */
class VelocityListener(private val context: PluginContext) : PlatformListener, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val registry = PlatformListenerRegistry<VelocityListener>(context, { listener ->
        VelocityRuntime.host(listener.ctx).server.eventManager.unregister(listener.owner, listener)
    })

    internal val listenerCount: Int
        get() = registry.size

    init {
        context.registerCloseableOnce(VelocityListener::class.java, this)
    }

    override fun <T> registerListener(event: Class<T>, priority: EventPriority, ignoreCancelled: Boolean, func: (T) -> Unit): ProxyListener {
        error("Unsupported")
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> registerListener(event: Class<T>, postOrder: PostOrder, func: (T) -> Unit): ProxyListener {
        val ctx = context
        val owner = VelocityRuntime.nativePlugin(ctx)
        val server = VelocityRuntime.host(ctx).server
        val listener = VelocityListener(event, ctx, owner) { ev ->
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
            server.eventManager.register(owner, event as Class<Any>, com.velocitypowered.api.event.PostOrder.values()[postOrder.ordinal], listener)
        }
        return listener
    }

    override fun unregisterListener(proxyListener: ProxyListener) {
        if (proxyListener is VelocityListener) registry.unregister(proxyListener)
    }

    override fun close() = registry.close()

    class VelocityListener(
        private val clazz: Class<*>,
        val ctx: PluginContext,
        val owner: Any,
        val consumer: (Any) -> Unit,
    ) : ProxyListener, EventHandler<Any> {

        override fun execute(event: Any) {
            if (clazz.isAssignableFrom(event.javaClass)) {
                consumer(event)
            }
        }
    }
}

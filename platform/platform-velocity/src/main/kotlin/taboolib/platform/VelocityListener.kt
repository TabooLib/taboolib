package taboolib.platform

import com.velocitypowered.api.event.EventHandler
import taboolib.common.TabooLib
import taboolib.common.platform.event.EventPriority
import taboolib.common.platform.event.PostOrder
import taboolib.common.platform.event.ProxyListener
import taboolib.common.platform.service.PlatformListener
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.util.concurrent.CopyOnWriteArrayList

/**
 * TabooLib
 * taboolib.platform.VelocityListener
 */
class VelocityListener(private val context: PluginContext) : PlatformListener, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val stateLock = Any()
    private val registeredListeners = CopyOnWriteArrayList<VelocityListener>()

    @Volatile
    private var closed = false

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
            if (!closed && !ctx.isClosed) {
                ScopedContext.runWith(ctx) {
                    func(ev as T)
                }
            }
        }
        synchronized(stateLock) {
            if (closed || ctx.isClosed) {
                return listener
            }
            server.eventManager.register(owner, event as Class<Any>, com.velocitypowered.api.event.PostOrder.values()[postOrder.ordinal], listener)
            registeredListeners.add(listener)
        }
        return listener
    }

    override fun unregisterListener(proxyListener: ProxyListener) {
        val listener = proxyListener as? VelocityListener ?: return
        synchronized(stateLock) {
            registeredListeners.remove(listener)
            runCatching {
                VelocityRuntime.host(listener.ctx).server.eventManager.unregister(listener.owner, listener)
            }
        }
    }

    override fun close() {
        val snapshot: List<VelocityListener>
        synchronized(stateLock) {
            if (closed) return
            closed = true
            snapshot = ArrayList(registeredListeners)
            registeredListeners.clear()
        }
        for (listener in snapshot) {
            runCatching {
                VelocityRuntime.host(listener.ctx).server.eventManager.unregister(listener.owner, listener)
            }
        }
    }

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

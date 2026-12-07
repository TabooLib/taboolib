package taboolib.common.platform.function

import taboolib.common.TabooLib
import taboolib.common.event.InternalEventBus
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.event.EventPriority
import taboolib.common.platform.event.PostOrder
import taboolib.common.platform.event.ProxyListener
import taboolib.common.platform.service.PlatformListener
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.io.Closeable
import java.lang.invoke.MethodHandles
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

private val LISTENED_EVENTS_KEY = ContextKey.of<MutableSet<Class<*>>>("Listener.listenedEvents")

private fun listenedEvents(ctx: PluginContext): MutableSet<Class<*>> {
    return ctx.getOrPut(LISTENED_EVENTS_KEY) { Collections.newSetFromMap(ConcurrentHashMap()) }
}

private fun listenerService(ctx: PluginContext): PlatformListener {
    return PlatformFactory.services(ctx)?.listener ?: PlatformFactory.getService(ctx)
}

/**
 * 判定一个类是否在当前插件内被监听
 */
@Suppress("NOTHING_TO_INLINE")
inline fun Class<*>.isListened(): Boolean {
    return isListened(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun Class<*>.isListened(ctx: PluginContext): Boolean {
    return ctx.get(LISTENED_EVENTS_KEY)?.contains(this) == true || InternalEventBus.isListening(this)
}

/**
 * 注册一个 Bukkit/Nukkit 监听器
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <T> registerBukkitListener(
    event: Class<T>,
    priority: EventPriority = EventPriority.NORMAL,
    ignoreCancelled: Boolean = true,
    noinline func: Closeable.(T) -> Unit,
): ProxyListener {
    return registerBukkitListener(event, priority, ignoreCancelled, func, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

private fun <T> registerScopedListener(
    event: Class<T>,
    ctx: PluginContext,
    func: Closeable.(T) -> Unit,
    register: (PlatformListener, (T) -> Unit) -> ProxyListener,
): ProxyListener {
    listenedEvents(ctx) += event
    val closeableListener = CloseableListener(ctx)
    return register(listenerService(ctx)) { func(closeableListener, it) }.also {
        closeableListener.proxyListener = it
    }
}

fun <T> registerBukkitListener(
    event: Class<T>,
    priority: EventPriority = EventPriority.NORMAL,
    ignoreCancelled: Boolean = true,
    func: Closeable.(T) -> Unit,
    ctx: PluginContext,
): ProxyListener {
    return registerScopedListener(event, ctx, func) { service, handler ->
        service.registerListener(event, priority, ignoreCancelled, handler)
    }
}

/**
 * 注册一个 BungeeCord 监听器
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <T> registerBungeeListener(
    event: Class<T>,
    level: Int = 0,
    ignoreCancelled: Boolean = false,
    noinline func: Closeable.(T) -> Unit,
): ProxyListener {
    return registerBungeeListener(event, level, ignoreCancelled, func, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun <T> registerBungeeListener(
    event: Class<T>,
    level: Int = 0,
    ignoreCancelled: Boolean = false,
    func: Closeable.(T) -> Unit,
    ctx: PluginContext,
): ProxyListener {
    return registerScopedListener(event, ctx, func) { service, handler ->
        service.registerListener(event, level, ignoreCancelled, handler)
    }
}

/**
 * 注册一个 AfyBroker 监听器
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <T> registerAfyBrokerListener(
    event: Class<T>,
    level: Int = 0,
    ignoreCancelled: Boolean = false,
    noinline func: Closeable.(T) -> Unit,
): ProxyListener {
    return registerAfyBrokerListener(event, level, ignoreCancelled, func, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun <T> registerAfyBrokerListener(
    event: Class<T>,
    level: Int = 0,
    ignoreCancelled: Boolean = false,
    func: Closeable.(T) -> Unit,
    ctx: PluginContext,
): ProxyListener {
    return registerScopedListener(event, ctx, func) { service, handler ->
        service.registerListener(event, level, ignoreCancelled, handler)
    }
}

/**
 * 注册一个 Velocity 监听器
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <T> registerVelocityListener(
    event: Class<T>,
    postOrder: PostOrder = PostOrder.NORMAL,
    noinline func: Closeable.(T) -> Unit,
): ProxyListener {
    return registerVelocityListener(event, postOrder, func, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun <T> registerVelocityListener(
    event: Class<T>,
    postOrder: PostOrder = PostOrder.NORMAL,
    func: Closeable.(T) -> Unit,
    ctx: PluginContext,
): ProxyListener {
    return registerScopedListener(event, ctx, func) { service, handler ->
        service.registerListener(event, postOrder, handler)
    }
}

/**
 * 注销一个监听器
 */
@Suppress("NOTHING_TO_INLINE")
inline fun unregisterListener(proxyListener: ProxyListener) {
    unregisterListener(proxyListener, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
}

fun unregisterListener(proxyListener: ProxyListener, ctx: PluginContext) {
    listenerService(ctx).unregisterListener(proxyListener)
}

/**
 * 监听器包装类型（显式绑定所属 PluginContext，避免异步或卸载时注销错插件）
 */
private class CloseableListener(private val ctx: PluginContext) : Closeable {

    var proxyListener: ProxyListener? = null

    override fun close() {
        unregisterListener(proxyListener ?: error("close untimely"), ctx)
    }
}

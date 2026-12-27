package taboolib.platform

import org.bukkit.Bukkit
import org.bukkit.event.Event
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import taboolib.common.TabooLib
import taboolib.common.light.LightPluginClassLoader
import taboolib.common.platform.event.EventPriority
import taboolib.common.platform.event.ProxyListener
import taboolib.common.platform.service.PlatformListener
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * TabooLib
 * taboolib.platform.BukkitListener
 *
 * 6.5.0 改造要点：
 * - 显式绑定 {@link PluginContext} 与原生 Bukkit {@link Plugin}；
 * - 事件回调通过 {@link ScopedContext#runWith} 传播当前插件上下文；
 * - 追踪所有已注册监听器并在 {@link #close()}（插件卸载）时批量注销，彻底避免残留事件监听器钉住插件 ClassLoader。
 *
 * @author sky
 * @since 2021/6/17 12:22 上午
 */
class BukkitListener(private val context: PluginContext) : PlatformListener, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val stateLock = Any()
    private val registeredListeners = ConcurrentHashMap.newKeySet<ProxyListener>()
    @Volatile
    private var closed = false

    init {
        context.registerCloseableOnce(BukkitListener::class.java, this)
    }

    val nativePlugin: Plugin
        get() = BukkitPlatform.getNativePlugin(context)

    val plugin: Plugin
        get() = BukkitPlatform.getNativePlugin(context)

    @Suppress("UNCHECKED_CAST")
    override fun <T> registerListener(event: Class<T>, priority: EventPriority, ignoreCancelled: Boolean, func: (T) -> Unit): ProxyListener {
        val ctx = context
        // 类型检查
        if (Event::class.java.isAssignableFrom(event)) {
            val listener = BukkitListener(event, ctx) { func(it as T) }
            synchronized(stateLock) {
                if (closed || ctx.isClosed) {
                    return listener
                }
            }
            val ownerPlugin = try {
                BukkitPlatform.getNativePlugin(ctx)
            } catch (ex: IllegalStateException) {
                if (closed || ctx.isClosed) {
                    return listener
                }
                throw ex
            }
            val bukkitPriority = org.bukkit.event.EventPriority.values()[priority.ordinal]
            Bukkit.getPluginManager().registerEvent(event as Class<Event>, listener, bukkitPriority, listener, ownerPlugin, ignoreCancelled)
            var rollback = false
            synchronized(stateLock) {
                if (closed || ctx.isClosed) {
                    rollback = true
                } else {
                    registeredListeners.add(listener)
                }
            }
            if (rollback) {
                runCatching { HandlerList.unregisterAll(listener) }
            }
            return listener
        }
        error("Unsupported event type: ${event.name}")
    }

    override fun unregisterListener(proxyListener: ProxyListener) {
        synchronized(stateLock) {
            registeredListeners.remove(proxyListener)
        }
        HandlerList.unregisterAll(proxyListener as Listener)
    }

    override fun canResolveEventClass(className: String): Boolean {
        val ctxLoader = context.pluginClassLoader ?: return true
        // 仅在基于 JAR 的 URLClassLoader（真实 Bukkit/Paper 插件或轻插件）上启用资源快筛，自定义内存测试加载器直接回退 Class.forName
        if (ctxLoader !is URLClassLoader) return true
        val res = className.replace('.', '/') + ".class"
        if (ctxLoader is LightPluginClassLoader) {
            return ctxLoader.canResolveClassResource(res) || BukkitListener::class.java.classLoader.getResource(res) != null
        }
        if (ctxLoader.getResource(res) != null) return true
        if (BukkitListener::class.java.classLoader.getResource(res) != null) return true
        val plugins = runCatching { Bukkit.getPluginManager().plugins }.getOrNull() ?: return true
        if (plugins.isEmpty()) return true
        for (p in plugins) {
            val loader = p.javaClass.classLoader
            if (loader === ctxLoader) continue
            if (loader !is URLClassLoader) return true
            if (loader.getResource(res) != null) return true
        }
        return false
    }

    override fun close() {
        val snapshot: List<ProxyListener>
        synchronized(stateLock) {
            if (closed) {
                return
            }
            closed = true
            snapshot = ArrayList(registeredListeners)
            registeredListeners.clear()
        }
        snapshot.forEach { listener ->
            runCatching { HandlerList.unregisterAll(listener as Listener) }
        }
    }

    class BukkitListener(
        private val clazz: Class<*>,
        private val ctx: PluginContext,
        val consumer: (Any) -> Unit,
    ) : Listener, EventExecutor, ProxyListener {

        constructor(clazz: Class<*>, consumer: (Any) -> Unit) : this(clazz, TabooLib.activeContext(), consumer)

        val ignored = CopyOnWriteArraySet<Class<*>>()

        override fun execute(listener: Listener, event: Event) {
            if (ctx.isClosed) {
                return
            }
            if (ignored.contains(event.javaClass)) {
                return
            }
            if (clazz.isAssignableFrom(event.javaClass)) {
                val prev = ScopedContext.push(ctx)
                try {
                    consumer(event)
                } finally {
                    ScopedContext.pop(prev)
                }
            } else {
                ignored += event.javaClass
            }
        }
    }
}

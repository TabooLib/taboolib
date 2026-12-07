package taboolib.common.platform.event

import org.tabooproject.reflex.ClassAnnotation
import org.tabooproject.reflex.ClassMethod
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.event.InternalEvent
import taboolib.common.event.InternalEventBus
import taboolib.common.inject.ClassVisitor
import taboolib.common.platform.Awake
import taboolib.common.platform.Ghost
import taboolib.common.platform.KernelBindings
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.function.*
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.optional
import taboolib.common.util.t
import java.util.concurrent.ConcurrentHashMap

@Suppress("DuplicatedCode")
@Awake
class EventBus : ClassVisitor(-1) {

    private class LazyOwner(
        private val ctx: PluginContext?,
        private val owner: ReflexClass,
    ) {
        @Volatile
        private var cached: Any? = UNINITIALIZED

        fun get(): Any? {
            val cur = cached
            if (cur !== UNINITIALIZED) {
                return if (cur === NULL_INSTANCE) null else cur
            }
            synchronized(this) {
                val again = cached
                if (again !== UNINITIALIZED) {
                    return if (again === NULL_INSTANCE) null else again
                }
                val instance = if (ctx != null && !ctx.isClosed) {
                    ScopedContext.callWith(ctx) { findInstance(owner) }
                } else {
                    findInstance(owner)
                }
                cached = instance ?: NULL_INSTANCE
                return instance
            }
        }
    }

    override fun targetMethodAnnotations(): Set<String> {
        return setOf(SubscribeEvent::class.java.name)
    }

    @Suppress("UNCHECKED_CAST")
    override fun visit(method: ClassMethod, owner: ReflexClass) {
        val anno = method.getAnnotationIfPresent(SubscribeEvent::class.java) ?: return
        if (method.parameter.isNotEmpty()) {
            val activeCtx = TabooLib.activeContextOrNull()
            val bind = anno.property("bind", "")
            val param0 = method.parameter[0]
            val isOptionalParam = param0.name == OptionalEvent::class.java.name
            val optionalEvent = if (bind.isNotEmpty()) {
                resolveOptionalEventClass(bind, activeCtx)
            } else {
                null
            }
            if (isOptionalParam && optionalEvent == null) {
                return
            }
            val listenType = if (isOptionalParam) {
                OptionalEvent::class.java
            } else {
                resolveParameterEventClass(param0, activeCtx)
            }
            // 未找到事件类
            if (listenType == null) {
                // 忽略警告
                if (!method.isAnnotationPresent(Ghost::class.java)) {
                    warning(
                        """
                            事件 ${method.parameter[0].name} 未能找到，可使用 @Ghost 关闭此警告。
                            ${method.parameter[0].name} not found, use @Ghost to turn off this warning.
                        """.t()
                    )
                }
                return
            }
            optional(anno) {
                val kernelScoped = method.isAnnotationPresent(KernelScoped::class.java) || owner.structure.isAnnotationPresent(KernelScoped::class.java)
                if (kernelScoped) {
                    val key = buildBindingKey(owner, method)
                    val targetPlatform = runningPlatform
                    val lazyOwner = LazyOwner(null, owner)
                    KernelBindings.register(key) { host ->
                        if (runningPlatform != targetPlatform) {
                            null
                        } else {
                            registerForContext(host, method, listenType, optionalEvent, anno, lazyOwner)
                        }
                    }
                } else {
                    val targetCtx = activeCtx ?: TabooLib.activeContext()
                    val lazyOwner = LazyOwner(targetCtx, owner)
                    registerForContext(targetCtx, method, listenType, optionalEvent, anno, lazyOwner)
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun registerForContext(
        ctx: PluginContext,
        method: ClassMethod,
        listenType: Class<*>,
        optionalEvent: Class<*>?,
        anno: ClassAnnotation,
        owner: LazyOwner,
    ): AutoCloseable? {
        // 内部事件处理（同时支持直接类型与 OptionalEvent + bind）
        if (InternalEvent::class.java.isAssignableFrom(listenType)) {
            val priority = anno.enum("priority", EventPriority.NORMAL)
            val ignoreCancelled = anno.property("ignoreCancelled", false)
            val listener = ScopedContext.callWith(ctx) {
                InternalEventBus.listen(listenType as Class<InternalEvent>, priority.level, ignoreCancelled) { invoke(owner.get(), method, it) }
            }
            return AutoCloseable { listener.cancel() }
        }
        if (listenType == OptionalEvent::class.java && optionalEvent != null && InternalEvent::class.java.isAssignableFrom(optionalEvent)) {
            val priority = anno.enum("priority", EventPriority.NORMAL)
            val ignoreCancelled = anno.property("ignoreCancelled", false)
            val listener = ScopedContext.callWith(ctx) {
                InternalEventBus.listen(optionalEvent as Class<InternalEvent>, priority.level, ignoreCancelled) { invoke(owner.get(), method, it, true) }
            }
            return AutoCloseable { listener.cancel() }
        }
        // 判定运行平台
        val proxyListener = when (runningPlatform) {
            Platform.BUKKIT -> registerBukkit(ctx, method, listenType, optionalEvent, anno, owner)
            Platform.BUNGEE -> registerBungee(ctx, method, listenType, optionalEvent, anno, owner)
            Platform.VELOCITY -> registerVelocity(ctx, method, listenType, optionalEvent, anno, owner)
            Platform.AFYBROKER -> registerAfyBroker(ctx, method, listenType, optionalEvent, anno, owner)
            else -> null
        } ?: return null
        return AutoCloseable { unregisterListener(proxyListener, ctx) }
    }

    private fun buildBindingKey(owner: ReflexClass, method: ClassMethod): String {
        val params = method.parameter.joinToString(",") { it.name }
        return "event:${owner.name}#${method.name}($params)"
    }

    private fun registerBukkit(ctx: PluginContext, method: ClassMethod, listenType: Class<*>, optionalBind: Class<*>?, event: ClassAnnotation, owner: LazyOwner): ProxyListener? {
        val priority = event.enum("priority", EventPriority.NORMAL)
        val ignoreCancelled = event.property("ignoreCancelled", false)
        return if (listenType == OptionalEvent::class.java) {
            if (optionalBind != null) {
                registerBukkitListener(optionalBind, priority, ignoreCancelled, { invoke(owner.get(), method, it, true) }, ctx)
            } else {
                null
            }
        } else {
            registerBukkitListener(listenType, priority, ignoreCancelled, { invoke(owner.get(), method, it) }, ctx)
        }
    }

    private fun registerBungee(ctx: PluginContext, method: ClassMethod, listenType: Class<*>, optionalBind: Class<*>?, event: ClassAnnotation, owner: LazyOwner): ProxyListener? {
        val annoLevel = event.property("level", -1)
        val level = if (annoLevel != 0) annoLevel else event.enum("priority", EventPriority.NORMAL).level
        val ignoreCancelled = event.property("ignoreCancelled", false)
        return if (listenType == OptionalEvent::class.java) {
            if (optionalBind != null) {
                registerBungeeListener(optionalBind, level, ignoreCancelled, { invoke(owner.get(), method, it, true) }, ctx)
            } else {
                null
            }
        } else {
            registerBungeeListener(listenType, level, ignoreCancelled, { invoke(owner.get(), method, it) }, ctx)
        }
    }

    private fun registerAfyBroker(ctx: PluginContext, method: ClassMethod, listenType: Class<*>, optionalBind: Class<*>?, event: ClassAnnotation, owner: LazyOwner): ProxyListener? {
        val annoLevel = event.property("level", -1)
        val level = if (annoLevel != 0) annoLevel else event.enum("priority", EventPriority.NORMAL).level
        val ignoreCancelled = event.property("ignoreCancelled", false)
        return if (listenType == OptionalEvent::class.java) {
            if (optionalBind != null) {
                registerAfyBrokerListener(optionalBind, level, ignoreCancelled, { invoke(owner.get(), method, it, true) }, ctx)
            } else {
                null
            }
        } else {
            registerAfyBrokerListener(listenType, level, ignoreCancelled, { invoke(owner.get(), method, it) }, ctx)
        }
    }

    private fun registerVelocity(ctx: PluginContext, method: ClassMethod, listenType: Class<*>, optionalBind: Class<*>?, event: ClassAnnotation, owner: LazyOwner): ProxyListener? {
        val postOrder = event.enum("postOrder", PostOrder.NORMAL)
        return if (listenType == OptionalEvent::class.java) {
            if (optionalBind != null) {
                registerVelocityListener(optionalBind, postOrder, { invoke(owner.get(), method, it, true) }, ctx)
            } else {
                null
            }
        } else {
            registerVelocityListener(listenType, postOrder, { invoke(owner.get(), method, it) }, ctx)
        }
    }

    private fun canResolveOnPlatform(className: String, ctx: PluginContext?): Boolean {
        val listener = ctx?.let { PlatformFactory.services(it)?.listener } ?: return true
        return listener.canResolveEventClass(className)
    }

    private fun resolveParameterEventClass(param: org.tabooproject.reflex.LazyClass, ctx: PluginContext?): Class<*>? {
        val cache = ctx?.getOrPut(EVENT_CLASS_CACHE_KEY) { ConcurrentHashMap() }
        val paramName = param.name
        if (cache != null) {
            val cached = cache[paramName]
            if (cached != null) {
                return if (cached === MISSING_EVENT) null else cached as Class<*>
            }
        }
        if (!canResolveOnPlatform(paramName, ctx)) {
            cache?.putIfAbsent(paramName, MISSING_EVENT)
            return null
        }
        val resolved = try {
            param.instance
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: NoClassDefFoundError) {
            null
        }
        cache?.putIfAbsent(paramName, resolved ?: MISSING_EVENT)
        return resolved
    }

    private fun resolveOptionalEventClass(bind: String, ctx: PluginContext? = TabooLib.activeContextOrNull()): Class<*>? {
        val cache = ctx?.getOrPut(EVENT_CLASS_CACHE_KEY) { ConcurrentHashMap() }
        if (cache != null) {
            val cached = cache[bind]
            if (cached != null) {
                return if (cached === MISSING_EVENT) null else cached as Class<*>
            }
        }
        if (!canResolveOnPlatform(bind, ctx)) {
            cache?.putIfAbsent(bind, MISSING_EVENT)
            return null
        }
        // 共享核模式下必须优先走当前插件的类加载器，否则无法解析插件自定义或第三方插件事件类
        val pluginLoader = ctx?.pluginClassLoader
        var resolved: Class<*>? = null
        if (pluginLoader != null) {
            try {
                resolved = Class.forName(bind, false, pluginLoader)
            } catch (_: ClassNotFoundException) {
            } catch (_: NoClassDefFoundError) {
            }
        }
        if (resolved == null) {
            resolved = try {
                Class.forName(bind, false, EventBus::class.java.classLoader)
            } catch (_: ClassNotFoundException) {
                null
            } catch (_: NoClassDefFoundError) {
                null
            }
        }
        cache?.putIfAbsent(bind, resolved ?: MISSING_EVENT)
        return resolved
    }

    private fun invoke(obj: Any?, method: ClassMethod, it: Any, optional: Boolean = false) {
        if (obj != null) {
            method.invoke(obj, if (optional) OptionalEvent(it) else it)
        } else {
            method.invokeStatic(if (optional) OptionalEvent(it) else it)
        }
    }

    override fun getLifeCycle(): LifeCycle {
        return LifeCycle.ENABLE
    }

    companion object {
        private val UNINITIALIZED = Any()
        private val NULL_INSTANCE = Any()
        private val MISSING_EVENT = Any()
        private val EVENT_CLASS_CACHE_KEY = ContextKey.of<ConcurrentHashMap<String, Any>>("EventBus.eventClassCache")
    }
}
package taboolib.common.platform

import taboolib.common.TabooLib
import taboolib.common.platform.service.PlatformAdapter
import taboolib.common.platform.service.PlatformCommand
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformIO
import taboolib.common.platform.service.PlatformListener
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.kernel.KernelHostHandler
import java.lang.invoke.MethodHandles
import java.util.concurrent.ConcurrentHashMap

/**
 * 插件作用域的服务与 API 注册中心。
 *
 * - 平台核心服务（`PlatformIO` / `PlatformExecutor` / `PlatformListener` / `PlatformCommand` / `PlatformAdapter`）
 *   由各平台运行时通过 [bindPlatform] 一次性装配，并同步维护强类型 [PlatformServices] 槽位；
 * - 插件自定义 `@PlatformService` 与业务 API 按 [PluginContext] 隔离管理。
 */
@Suppress("UNCHECKED_CAST")
object PlatformFactory {

    private val SERVICE_KEY = ContextKey.of<ConcurrentHashMap<String, Any>>("PlatformFactory.services")
    private val SERVICES_KEY = ContextKey.of<PlatformServices>("PlatformFactory.platformServices")

    @Volatile
    private var sharedAdapter: PlatformAdapter? = null

    private val scopedAdapters = ConcurrentHashMap.newKeySet<PluginContext>()

    private val sharedAdapterKernelHandler = object : KernelHostHandler {
        override fun id(): String {
            return "taboolib:platform-factory-shared-adapter"
        }

        override fun onKernelStart(hostContext: PluginContext) {
        }

        override fun onHostHandoff(oldHost: PluginContext, newHost: PluginContext) {
        }

        override fun onKernelStop(lastHost: PluginContext) {
            sharedAdapter = null
        }
    }

    /** 已被唤醒的类（按当前 PluginContext 隔离） */
    @Deprecated("请改用 TabooLib.getAwakenedClasses(ctx)")
    val awokenMap: ConcurrentHashMap<String, Any>
        get() = TabooLib.getAwakenedClasses() as ConcurrentHashMap<String, Any>

    /** 已注册的跨平台服务（按当前 PluginContext 隔离） */
    @Deprecated("请改用 getService(ctx) / registerService(name, instance, ctx)")
    val serviceMap: ConcurrentHashMap<String, Any>
        get() = TabooLib.activeContext().getOrPut(SERVICE_KEY) { ConcurrentHashMap() }

    /** 同步关闭一组上下文后一次扫描共享缓存；嵌套关闭沿用外层批次。 */
    fun batchCacheEvictions(close: () -> Unit) {
        PluginBootstrap.batchCacheEvictions(close)
    }

    @JvmStatic
    private fun init() {
        PluginBootstrap.initContext(TabooLib.activeContext())
    }

    /** 为指定插件上下文初始化生命周期注入与卸载回收任务（幂等）。 */
    fun initContext(ctx: PluginContext) {
        PluginBootstrap.initContext(ctx)
    }

    /** 幂等释放指定插件上下文中所有实现 [Releasable] 的已唤醒对象。 */
    fun releaseAwoken(ctx: PluginContext = TabooLib.activeContext()) {
        PluginBootstrap.releaseAwoken(ctx)
    }

    /**
     * 为指定插件上下文绑定平台核心服务集合（供各平台运行时调用）。
     *
     * @param sharedAdapter 为 `true` 时表示该 [PlatformAdapter] 为全平台共享无状态单例，启用热路径零查表直通。
     */
    @JvmOverloads
    fun bindPlatform(ctx: PluginContext, services: PlatformServices, sharedAdapter: Boolean = false) {
        ctx.put(SERVICES_KEY, services)
        val map = ctx.getOrPut(SERVICE_KEY) { ConcurrentHashMap() }
        val awoken = TabooLib.getAwakenedClasses(ctx)
        val entries = listOf(
            PlatformIO::class.java to services.io,
            PlatformExecutor::class.java to services.executor,
            PlatformListener::class.java to services.listener,
            PlatformCommand::class.java to services.command,
            PlatformAdapter::class.java to services.adapter,
        )
        for ((iface, impl) in entries) {
            if (impl != null) {
                map[iface.name] = impl
                awoken[impl.javaClass.name] = impl
            }
        }
        val adapter = services.adapter
        if (adapter != null) {
            bindAdapter(ctx, adapter, sharedAdapter)
        }
    }

    /** 获取指定插件上下文绑定的平台核心服务集合 */
    fun services(ctx: PluginContext): PlatformServices? {
        return ctx.get(SERVICES_KEY)
    }

    /** 获取指定插件上下文已注册的服务只读快照 */
    fun registeredServices(ctx: PluginContext): Map<String, Any> {
        return ctx.get(SERVICE_KEY) ?: emptyMap()
    }

    /** 热路径解析平台适配器：无上下文覆写时直接返回全平台共享单例 */
    fun adapter(): PlatformAdapter {
        val global = sharedAdapter
        if (scopedAdapters.isEmpty() && global != null) {
            return global
        }
        val ctx = ScopedContext.currentOrNull() ?: TabooLib.activeContextOrNull()
        val scoped = ctx?.get(SERVICES_KEY)?.adapter
        return scoped ?: global ?: error("Service (${PlatformAdapter::class.java.name}) not found")
    }

    /** 解析指定插件上下文的平台适配器 */
    fun adapter(ctx: PluginContext): PlatformAdapter {
        return ctx.get(SERVICES_KEY)?.adapter ?: sharedAdapter ?: getService(ctx)
    }

    /** 获取已被唤醒的 API 实例 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun <T> getAPI(name: String): T {
        return getAPI(name, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
    }

    fun <T> getAPI(name: String, ctx: PluginContext): T {
        val map = TabooLib.getAwakenedClasses(ctx)
        return (map[name] ?: error("API ($name) not found in plugin ${ctx.pluginId}, currently: ${map.keys}")) as T
    }

    /** 获取已被唤醒的 API 实例（可能为空） */
    @Suppress("NOTHING_TO_INLINE")
    inline fun <T> getAPIOrNull(name: String): T? {
        return getAPIOrNull(name, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
    }

    fun <T> getAPIOrNull(name: String, ctx: PluginContext): T? {
        return TabooLib.getAwakenedClasses(ctx)[name] as? T
    }

    /** 获取已注册的跨平台服务 */
    @Suppress("NOTHING_TO_INLINE")
    inline fun <T> getService(name: String): T {
        return getService(name, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
    }

    fun <T> getService(name: String, ctx: PluginContext): T {
        val map = ctx.get(SERVICE_KEY)
        return (map?.get(name)
            ?: error("Service ($name) not found in plugin ${ctx.pluginId}, currently: ${map?.keys ?: emptySet<String>()}")) as T
    }

    /** 获取已注册的跨平台服务（可能为空） */
    @Suppress("NOTHING_TO_INLINE")
    inline fun <T> getServiceOrNull(name: String): T? {
        return getServiceOrNull(name, TabooLib.contextOf(MethodHandles.lookup().lookupClass()))
    }

    fun <T> getServiceOrNull(name: String, ctx: PluginContext): T? {
        return ctx.get(SERVICE_KEY)?.get(name) as? T
    }

    /** 获取已被唤醒的 API 实例 */
    inline fun <reified T> getAPI(): T {
        return getAPI(T::class.java.name)
    }

    inline fun <reified T> getAPI(ctx: PluginContext): T {
        return getAPI(T::class.java.name, ctx)
    }

    /** 获取已被唤醒的 API 实例（可能为空） */
    inline fun <reified T> getAPIOrNull(): T? {
        return getAPIOrNull(T::class.java.name)
    }

    inline fun <reified T> getAPIOrNull(ctx: PluginContext): T? {
        return getAPIOrNull(T::class.java.name, ctx)
    }

    /** 获取已注册的跨平台服务 */
    inline fun <reified T> getService(): T {
        return getService(T::class.java.name)
    }

    inline fun <reified T> getService(ctx: PluginContext): T {
        return getService(T::class.java.name, ctx)
    }

    /** 获取已注册的跨平台服务（可能为空） */
    inline fun <reified T> getServiceOrNull(): T? {
        return getServiceOrNull(T::class.java.name)
    }

    inline fun <reified T> getServiceOrNull(ctx: PluginContext): T? {
        return getServiceOrNull(T::class.java.name, ctx)
    }

    /** 注册 API 实例 */
    @JvmOverloads
    fun registerAPI(name: String, instance: Any, ctx: PluginContext = TabooLib.activeContext()) {
        TabooLib.getAwakenedClasses(ctx)[name] = instance
    }

    inline fun <reified T : Any> registerAPI(instance: T) {
        registerAPI(T::class.java.name, instance)
    }

    inline fun <reified T : Any> registerAPI(instance: T, ctx: PluginContext) {
        registerAPI(T::class.java.name, instance, ctx)
    }

    /** 注册跨平台服务 */
    @JvmOverloads
    fun registerService(name: String, instance: Any, ctx: PluginContext = TabooLib.activeContext()) {
        ctx.getOrPut(SERVICE_KEY) { ConcurrentHashMap() }[name] = instance
        syncBuiltInSlot(ctx, name, instance)
    }

    /** 仅在未注册时写入跨平台服务（不覆盖已绑定的上下文服务） */
    @JvmOverloads
    fun registerServiceIfAbsent(name: String, instance: Any, ctx: PluginContext = TabooLib.activeContext()): Boolean {
        val map = ctx.getOrPut(SERVICE_KEY) { ConcurrentHashMap() }
        if (map.putIfAbsent(name, instance) != null) {
            return false
        }
        syncBuiltInSlot(ctx, name, instance)
        return true
    }

    inline fun <reified T : Any> registerService(instance: T) {
        registerService(T::class.java.name, instance)
    }

    inline fun <reified T : Any> registerService(instance: T, ctx: PluginContext) {
        registerService(T::class.java.name, instance, ctx)
    }

    private fun bindAdapter(ctx: PluginContext, adapter: PlatformAdapter, shared: Boolean) {
        if (shared) {
            sharedAdapter = adapter
            KernelHooks.registerKernelHandler(sharedAdapterKernelHandler)
            return
        }
        if (scopedAdapters.add(ctx)) {
            ctx.addCloseable { scopedAdapters.remove(ctx) }
        }
    }

    private fun syncBuiltInSlot(ctx: PluginContext, ifaceName: String, instance: Any) {
        when (ifaceName) {
            PlatformIO::class.java.name -> ctx.getOrPut(SERVICES_KEY) { PlatformServices() }.io = instance as PlatformIO
            PlatformExecutor::class.java.name -> ctx.getOrPut(SERVICES_KEY) { PlatformServices() }.executor = instance as PlatformExecutor
            PlatformListener::class.java.name -> ctx.getOrPut(SERVICES_KEY) { PlatformServices() }.listener = instance as PlatformListener
            PlatformCommand::class.java.name -> ctx.getOrPut(SERVICES_KEY) { PlatformServices() }.command = instance as PlatformCommand
            PlatformAdapter::class.java.name -> {
                val adapter = instance as PlatformAdapter
                ctx.getOrPut(SERVICES_KEY) { PlatformServices() }.adapter = adapter
                bindAdapter(ctx, adapter, shared = false)
            }
        }
    }
}

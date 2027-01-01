package taboolib.common.platform

import org.tabooproject.reflex.ClassAnalyser
import org.tabooproject.reflex.Reflex
import taboolib.boot.Environment
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.env.RuntimeDependencies
import taboolib.common.env.RuntimeDependency
import taboolib.common.env.RuntimeEnv
import taboolib.common.env.RuntimeResource
import taboolib.common.env.RuntimeResources
import taboolib.common.inject.ClassIndexResolver
import taboolib.common.inject.ClassVisitor
import taboolib.common.inject.ClassVisitorHandler
import taboolib.common.platform.function.registerLifeCycleTask
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.util.t
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 插件上下文引导装配器与卸载回收器（从 [PlatformFactory] 拆离）。
 *
 * 职责单一：
 * 1. `CONST` 阶段基于编译期 `ClassIndex` 按需注入运行环境、实例化 [Plugin] 主类并唤醒 `@Awake` / `ClassVisitor` / 自定义 `@PlatformService`；
 * 2. `DISABLE` 阶段注销命令并幂等释放实现 [Releasable] 的已唤醒实例；
 * 3. 管理卸载时的 Reflex 缓存批处理驱逐。
 */
internal object PluginBootstrap {

    private val INITIALIZED_KEY = ContextKey.of<Boolean>("PluginBootstrap.initialized")
    private val RELEASED_AWOKEN_KEY = ContextKey.of<MutableSet<Releasable>>("PluginBootstrap.releasedAwoken")
    private val CLEANUP_REGISTERED_KEY = ContextKey.of<Boolean>("PluginBootstrap.cleanupRegistered")
    private val closingLoaders = ThreadLocal<MutableSet<ClassLoader>>()

    private val RUNTIME_ENV_ANNOTATIONS = arrayOf(
        RuntimeDependency::class.java.name,
        RuntimeDependencies::class.java.name,
        RuntimeResource::class.java.name,
        RuntimeResources::class.java.name,
    )

    fun registerCacheCleanup(ctx: PluginContext) {
        if (ctx.putIfAbsent(CLEANUP_REGISTERED_KEY, true) != null) return
        ctx.registerCloseableOnce(CLEANUP_REGISTERED_KEY) {
            ctx.pluginClassLoader?.let { loader ->
                val batch = closingLoaders.get()
                if (batch == null) Reflex.evict(loader) else batch.add(loader)
            }
        }
    }

    /** 同步关闭一组上下文后一次扫描共享缓存；嵌套关闭沿用外层批次。 */
    fun batchCacheEvictions(close: () -> Unit) {
        if (closingLoaders.get() != null) return close()
        val batch = Collections.newSetFromMap(IdentityHashMap<ClassLoader, Boolean>())
        closingLoaders.set(batch)
        try {
            close()
        } finally {
            closingLoaders.remove()
            if (batch.isNotEmpty()) Reflex.evict(*batch.toTypedArray())
        }
    }

    /**
     * 为指定插件上下文初始化生命周期注入与卸载回收任务（幂等）。
     * 基于编译期 [org.tabooproject.reflex.index.ClassIndex] 按需精确加载，零全包扫盘、零磁盘 `BinaryCache`。
     */
    fun initContext(ctx: PluginContext) {
        if (ctx.putIfAbsent(INITIALIZED_KEY, true) != null) {
            return
        }
        registerCacheCleanup(ctx)
        ClassVisitorHandler.init(ctx)

        registerLifeCycleTask(LifeCycle.CONST, 0, {
            try {
                LifeCycle.values().forEach { ClassVisitorHandler.register(ClassVisitorAwake(it), ctx) }
            } catch (_: NoClassDefFoundError) {
            }
            injectByIndex(ctx)
        }, ctx)

        registerLifeCycleTask(LifeCycle.DISABLE, 1, {
            runCatching { PlatformFactory.services(ctx)?.command?.unregisterCommands() }
            releaseAwoken(ctx)
        }, ctx)
    }

    /**
     * 幂等释放指定插件上下文中所有实现 [Releasable] 的已唤醒对象，确保每个实例在卸载期间恰好释放一次。
     */
    fun releaseAwoken(ctx: PluginContext) {
        val released = ctx.getOrPut(RELEASED_AWOKEN_KEY) {
            Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))
        }
        TabooLib.getAwakenedClasses(ctx).values.forEach {
            if (it is Releasable && released.add(it)) {
                runCatching { it.release() }
            }
        }
    }

    private fun contextClassFinder(ctx: PluginContext): ClassAnalyser.ClassFinder {
        val loader = ctx.pluginClassLoader ?: TabooLib::class.java.classLoader
        return ClassAnalyser.ClassFinder.of(loader)
    }

    private fun injectByIndex(ctx: PluginContext) {
        val time = System.nanoTime()
        val index = ClassIndexResolver.indexView(ctx)
        val classFinder = contextClassFinder(ctx)

        // 1. 按需加载运行环境（@RuntimeDependency / @RuntimeResource）
        val envNames = LinkedHashSet<String>()
        for (anno in RUNTIME_ENV_ANNOTATIONS) {
            envNames.addAll(index.classesWithClassAnnotation(anno))
        }
        var injected = 0
        for (cls in ClassIndexResolver.resolveFiltered(envNames, ctx)) {
            try {
                injected += RuntimeEnv.ENV.inject(cls)
            } catch (_: NoClassDefFoundError) {
            } catch (ex: Throwable) {
                ex.printStackTrace()
            }
        }

        // 2. 代理主类（Plugin 直接子类）
        if (Plugin.getInstance(ctx) == null) {
            val mainNames = index.directSubTypesOf(Plugin::class.java.name)
            for (cls in ClassIndexResolver.resolveFiltered(mainNames, ctx)) {
                if (Plugin.getInstance(ctx) == null) {
                    Plugin.setInstance((cls.getInstance(classFinder) ?: cls.newInstance()) as Plugin, ctx)
                }
            }
        }

        // 3. 自唤醒类（@Awake 类：注册 ClassVisitor、自定义 @PlatformService 与插件单例）
        val awoken = TabooLib.getAwakenedClasses(ctx)
        val awakeNames = index.classesWithClassAnnotation(Awake::class.java.name)
        for (cls in ClassIndexResolver.resolveFiltered(awakeNames, ctx)) {
            val clsName = cls.name!!
            val existingBound = awoken[clsName]
            val instance = existingBound ?: (cls.getInstance(classFinder) ?: cls.newInstance())
            if (instance != null) {
                if (ClassVisitor::class.java.isInstance(instance)) {
                    ClassVisitorHandler.register(instance as ClassVisitor, ctx)
                }
                cls.interfaces.filter { it.hasAnnotation(PlatformService::class.java) }.forEach { iface ->
                    PlatformFactory.registerServiceIfAbsent(iface.name!!, instance, ctx)
                }
                awoken.putIfAbsent(clsName, instance)
            } else {
                TabooLib.error(
                    """
                        无法激活 ${cls.name} 的 @Awake 注解
                        Failed to enforce @Awake annotation on ${cls.name}
                    """.t()
                )
            }
        }

        // 4. 收集已注册且带过滤条件的 ClassVisitor 命中目标，后台低优先级并行预加载类与成员签名
        ClassVisitorHandler.preloadTargets(ctx, index)

        if (Environment.isDebugMode()) {
            val entries = PlatformFactory.registeredServices(ctx)
            TabooLib.debug("跨平台服务初始化完成，用时 {0} 毫秒。（编译期 ClassIndex: {1} 类）", (System.nanoTime() - time) / 1_000_000, index.allClassNames.size)
            TabooLib.debug("  唤醒: {0}", awoken.size)
            TabooLib.debug("  注入: {0}", injected)
            TabooLib.debug("  服务: {0}", entries.size)
            entries.forEach { (k, v) ->
                TabooLib.debug(" = {0} ({1})", k.substringAfterLast('.'), v.javaClass.simpleName)
            }
        }
    }
}

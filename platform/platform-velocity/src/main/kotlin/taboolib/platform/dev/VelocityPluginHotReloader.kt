package taboolib.platform.dev

import com.google.inject.AbstractModule
import com.google.inject.Module
import com.google.inject.name.Names
import com.velocitypowered.api.command.CommandManager
import com.velocitypowered.api.event.Continuation
import com.velocitypowered.api.event.EventHandler
import com.velocitypowered.api.event.EventManager
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.plugin.PluginContainer
import com.velocitypowered.api.plugin.PluginDescription
import com.velocitypowered.api.plugin.PluginManager
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.scheduler.ScheduledTask
import org.tabooproject.reflex.Reflex.Companion.getProperty
import org.tabooproject.reflex.Reflex.Companion.getPropertyOrNull
import org.tabooproject.reflex.Reflex.Companion.invokeMethod
import org.tabooproject.reflex.Reflex.Companion.invokeMethodOrNull
import taboolib.common.dev.AbstractPluginReloader
import taboolib.common.dev.DevReloadOutcome
import taboolib.platform.VelocityRuntime
import java.io.Closeable
import java.io.File
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Velocity 开发期常规插件热重载器（通过 `META-INF/services/taboolib.common.dev.DevPluginReloader` 注册）。
 *
 * 仅处理 Velocity 特有的单插件生命周期事件定向派发（`ProxyShutdownEvent` / `ProxyInitializeEvent`）、
 * `VelocityPluginManager` 注册表摘除、`PluginClassLoader.close()` 回收以及 `JavaPluginLoader` 重装；
 * 公共的依赖护栏、共享池保活与计时均由 [AbstractPluginReloader] 统一提供。
 */
open class VelocityPluginHotReloader(
    /** 可选显式绑定的代理实例；无参构造（SPI 模式）时动态解析当前运行的 [ProxyServer]。 */
    private val explicitServer: ProxyServer? = null,
) : AbstractPluginReloader<PluginContainer>() {

    /**
     * 解析当前生效的 [ProxyServer] 实例。
     */
    private fun server(): ProxyServer {
        return explicitServer ?: VelocityRuntime.proxyServer()
    }

    override fun platformId(): String {
        return "velocity"
    }

    override fun listPluginNames(): List<String> {
        return server().pluginManager.plugins.map { it.description.id }
    }

    override fun findPlugin(name: String): PluginContainer? {
        val pm = server().pluginManager
        pm.getPlugin(name.lowercase()).orElse(null)?.let { return it }
        return pm.plugins.firstOrNull { container ->
            val desc = container.description
            desc.id.equals(name, ignoreCase = true) || desc.name.orElse(null)?.equals(name, ignoreCase = true) == true
        }
    }

    override fun pluginNameOf(plugin: PluginContainer): String {
        return plugin.description.id
    }

    override fun pluginVersionOf(plugin: PluginContainer): String? {
        return plugin.description.version.orElse(null)
    }

    override fun checkTargetAllowed(plugin: PluginContainer, resolvedName: String): String? {
        if (resolvedName.equals("velocity", ignoreCase = true) || !plugin.instance.isPresent) {
            return "Cannot hot-reload virtual/built-in Velocity plugin '$resolvedName'."
        }
        return null
    }

    override fun resolveSourceJar(plugin: PluginContainer): File? {
        plugin.description.source.orElse(null)?.toFile()?.takeIf { it.isFile }?.let { return it }
        return plugin.instance.orElse(null)?.let { resolveCodeSourceFile(it) }
    }

    override fun findDependents(target: PluginContainer, resolvedName: String): Dependents {
        val hard = ArrayList<String>()
        val soft = ArrayList<String>()
        for (other in server().pluginManager.plugins) {
            if (other === target) continue
            for (dep in other.description.dependencies) {
                if (!dep.id.equals(resolvedName, ignoreCase = true)) continue
                if (dep.isOptional) soft += other.description.id else hard += other.description.id
            }
        }
        return Dependents(hard, soft)
    }

    override fun unloadPlugin(plugin: PluginContainer) {
        val server = server()
        val pm = server.pluginManager
        val instance = plugin.instance.orElse(null)
        val pluginCl = instance?.javaClass?.classLoader

        dispatchLifecycleEvent(server, plugin, ProxyShutdownEvent())
        if (instance != null) {
            runCatching { server.eventManager.unregisterListeners(instance) }
            runCatching {
                server.scheduler.invokeMethodOrNull<Collection<ScheduledTask>>("tasksByPlugin", instance, remap = false)
                    ?.forEach { it.cancel() }
            }
            unregisterPluginCommands(server, instance)
        }
        plugin.getPropertyOrNull<ExecutorService>("service", remap = false)?.let { runCatching { it.shutdownNow() } }
        pm.getProperty<MutableMap<String, PluginContainer>>("pluginsById", remap = false)?.entries?.removeIf { it.value === plugin }
        pm.getProperty<MutableMap<Any, PluginContainer>>("pluginInstances", remap = false)?.entries?.removeIf { it.value === plugin }
        if (pluginCl is Closeable) {
            runCatching { pluginCl.close() }
        }
    }

    override fun loadPlugin(jarFile: File): PluginContainer {
        val server = server()
        val pm = server.pluginManager
        val loaderCl = pm.javaClass.classLoader
        val javaLoaderClass = Class.forName(JAVA_PLUGIN_LOADER, false, loaderCl)
        val containerClass = Class.forName(VELOCITY_PLUGIN_CONTAINER, false, loaderCl)
        val baseDir = jarFile.parentFile?.toPath() ?: jarFile.toPath().parent
        val javaLoader = javaLoaderClass.getConstructor(ProxyServer::class.java, Path::class.java).newInstance(server, baseDir)

        val candidate = javaLoader.invokeMethod<PluginDescription>("loadCandidate", jarFile.toPath(), remap = false)
            ?: throw IllegalStateException("JavaPluginLoader.loadCandidate returned null for ${jarFile.name}")
        val realDesc = javaLoader.invokeMethod<PluginDescription>("createPluginFromCandidate", candidate, remap = false)
            ?: throw IllegalStateException("JavaPluginLoader.createPluginFromCandidate returned null for ${jarFile.name}")

        var createdCl: ClassLoader? = realDesc.getPropertyOrNull<Class<*>>("mainClass", remap = false)?.classLoader
        try {
            val container = containerClass.getConstructor(PluginDescription::class.java).newInstance(realDesc) as PluginContainer
            val pluginModule = javaLoader.invokeMethod<Module>("createModule", container, remap = false)
                ?: throw IllegalStateException("JavaPluginLoader.createModule returned null for ${realDesc.id}")
            val serverModule = createServerModule(server, container)
            val createPluginMethod = javaLoaderClass.getMethod(
                "createPlugin",
                PluginContainer::class.java,
                Array<Module>::class.java
            )
            createPluginMethod.invoke(javaLoader, container, arrayOf(pluginModule, serverModule))
            createdCl = container.instance.orElse(null)?.javaClass?.classLoader ?: createdCl
            pm.invokeMethod<Void>("registerPlugin", container, remap = false)
            container.instance.orElse(null)?.let { inst ->
                server.eventManager.invokeMethodOrNull<Void>("registerInternally", container, inst, remap = false)
            }
            return container
        } catch (ex: Throwable) {
            if (createdCl is Closeable) runCatching { createdCl.close() }
            throw ex
        }
    }

    override fun enablePlugin(plugin: PluginContainer): Boolean {
        dispatchLifecycleEvent(server(), plugin, ProxyInitializeEvent())
        return plugin.instance.isPresent
    }

    /**
     * 仅向指定插件定向派发 Velocity 代理生命周期事件（`ProxyShutdownEvent` / `ProxyInitializeEvent`），
     * 避免广播给代理内其他正在运行的插件。
     *
     * @param server    Velocity 代理服务端实例
     * @param container 目标插件容器
     * @param event     生命周期事件实例
     */
    @Suppress("UNCHECKED_CAST")
    private fun dispatchLifecycleEvent(server: ProxyServer, container: PluginContainer, event: Any) {
        val handlersByType = server.eventManager.getPropertyOrNull<Any>("handlersByType", remap = false)
        val registrations = handlersByType
            ?.invokeMethodOrNull<Collection<Any>>("get", event.javaClass, remap = false)
            ?.filter { it.getPropertyOrNull<PluginContainer>("plugin", remap = false) === container }
            ?.sortedBy { it.getPropertyOrNull<Short>("order", remap = false) ?: 0 }
        if (registrations != null && registrations.isNotEmpty()) {
            for (reg in registrations) {
                val handler = reg.getPropertyOrNull<EventHandler<Any>>("handler", remap = false) ?: continue
                invokeEventHandlerSync(handler, event)
            }
            return
        }
        // 非标准 VelocityEventManager（如单测环境）回退到主类 @Subscribe 扫描
        val instance = container.instance.orElse(null) ?: return
        for (method in instance.javaClass.methods) {
            if (!method.isAnnotationPresent(Subscribe::class.java)) continue
            if (method.parameterCount == 1 && method.parameterTypes[0].isAssignableFrom(event.javaClass)) {
                method.isAccessible = true
                method.invoke(instance, event)
            }
        }
    }

    /**
     * 同步执行单个 Velocity [EventHandler]，并在其返回异步 [com.velocitypowered.api.event.EventTask] 时等待完成。
     *
     * @param handler 事件处理器
     * @param event   事件对象
     */
    private fun invokeEventHandlerSync(handler: EventHandler<Any>, event: Any) {
        val task = handler.executeAsync(event) ?: return
        val latch = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        task.execute(object : Continuation {
            override fun resume() {
                latch.countDown()
            }

            override fun resumeWithException(exception: Throwable) {
                error.set(exception)
                latch.countDown()
            }
        })
        latch.await(30, TimeUnit.SECONDS)
        error.get()?.let { throw it }
    }

    /**
     * 注销 Velocity 命令管理器中归属指定插件实例的全部命令（兼容 Velocity 3.1 ~ 3.4）。
     *
     * @param server   Velocity 代理服务端实例
     * @param instance 旧插件主类实例
     */
    private fun unregisterPluginCommands(server: ProxyServer, instance: Any) {
        val cm = server.commandManager
        for (alias in cm.aliases.toList()) {
            val meta = cm.getCommandMeta(alias) ?: continue
            val owner = meta.invokeMethodOrNull<Any>("getPlugin", remap = false) ?: continue
            if (owner === instance) {
                runCatching { cm.unregister(meta) }
            }
        }
    }

    /**
     * 构造与 `VelocityPluginManager` 等价的 Guice 公共绑定模块（绑定代理服务与全部活跃 `PluginContainer`）。
     *
     * @param server       Velocity 代理服务端实例
     * @param newContainer 待创建的新插件容器
     * @return Guice 公共绑定模块
     */
    private fun createServerModule(server: ProxyServer, newContainer: PluginContainer): Module {
        val allContainers = LinkedHashSet<PluginContainer>(server.pluginManager.plugins)
        allContainers += newContainer
        return object : AbstractModule() {
            override fun configure() {
                bind(ProxyServer::class.java).toInstance(server)
                bind(PluginManager::class.java).toInstance(server.pluginManager)
                bind(EventManager::class.java).toInstance(server.eventManager)
                bind(CommandManager::class.java).toInstance(server.commandManager)
                for (c in allContainers) {
                    bind(PluginContainer::class.java).annotatedWith(Names.named(c.description.id)).toInstance(c)
                }
            }
        }
    }

    companion object {

        private const val JAVA_PLUGIN_LOADER = "com.velocitypowered.proxy.plugin.loader.java.JavaPluginLoader"
        private const val VELOCITY_PLUGIN_CONTAINER = "com.velocitypowered.proxy.plugin.loader.VelocityPluginContainer"

        /**
         * 在指定 [ProxyServer] 上执行单个 Velocity 插件热重载。
         *
         * @param server     Velocity 代理服务端实例
         * @param pluginName 目标插件 ID 或名称
         * @param force      是否忽略硬依赖护栏强制重载
         * @return 热重载执行结果
         */
        @JvmStatic
        @JvmOverloads
        fun reload(server: ProxyServer, pluginName: String, force: Boolean = false): DevReloadOutcome {
            return VelocityPluginHotReloader(server).reload(pluginName, force)
        }
    }
}

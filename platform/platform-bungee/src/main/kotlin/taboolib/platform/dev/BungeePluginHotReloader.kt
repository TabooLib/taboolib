package taboolib.platform.dev

import net.md_5.bungee.api.ProxyServer
import net.md_5.bungee.api.plugin.Plugin
import net.md_5.bungee.api.plugin.PluginDescription
import net.md_5.bungee.api.plugin.PluginManager
import org.tabooproject.reflex.Reflex.Companion.getProperty
import org.tabooproject.reflex.Reflex.Companion.getPropertyOrNull
import org.tabooproject.reflex.Reflex.Companion.invokeMethod
import org.tabooproject.reflex.Reflex.Companion.invokeMethodOrNull
import org.yaml.snakeyaml.Yaml
import taboolib.common.dev.AbstractPluginReloader
import taboolib.common.dev.DevReloadOutcome
import taboolib.platform.BungeeRuntime
import java.io.Closeable
import java.io.File
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.jar.JarFile

/**
 * BungeeCord / Waterfall 开发期常规插件热重载器（通过 `META-INF/services/taboolib.common.dev.DevPluginReloader` 注册）。
 *
 * 仅处理 BungeeCord 特有的 `PluginClassloader` 多版本构造器适配、`allLoaders` 清理、
 * `Plugin.service` 线程池停机与 `bungee.yml` 解析；公共护栏与共享池保活均由 [AbstractPluginReloader] 提供。
 */
class BungeePluginHotReloader(
    /** 可选显式绑定的代理实例；无参构造（SPI 模式）时动态解析当前运行的 [ProxyServer]。 */
    private val explicitProxy: ProxyServer? = null,
) : AbstractPluginReloader<Plugin>() {

    /**
     * 解析当前生效的 [ProxyServer] 实例。
     */
    private fun proxy(): ProxyServer {
        return explicitProxy ?: BungeeRuntime.proxyServer()
    }

    override fun platformId(): String {
        return "bungee"
    }

    override fun listPluginNames(): List<String> {
        return proxy().pluginManager.plugins.map { it.description.name }
    }

    override fun findPlugin(name: String): Plugin? {
        val pm = proxy().pluginManager
        return pm.getPlugin(name) ?: pm.plugins.firstOrNull { it.description?.name?.equals(name, ignoreCase = true) == true }
    }

    override fun pluginNameOf(plugin: Plugin): String? {
        return plugin.description?.name
    }

    override fun pluginVersionOf(plugin: Plugin): String? {
        return plugin.description?.version
    }

    override fun resolveSourceJar(plugin: Plugin): File? {
        plugin.file?.takeIf { it.isFile }?.let { return it }
        plugin.description?.file?.takeIf { it.isFile }?.let { return it }
        return resolveCodeSourceFile(plugin)
    }

    override fun findDependents(target: Plugin, resolvedName: String): Dependents {
        val hard = ArrayList<String>()
        val soft = ArrayList<String>()
        for (other in proxy().pluginManager.plugins) {
            if (other === target) continue
            val desc = other.description ?: continue
            when {
                desc.depends?.any { it.equals(resolvedName, ignoreCase = true) } == true -> hard += desc.name
                desc.softDepends?.any { it.equals(resolvedName, ignoreCase = true) } == true -> soft += desc.name
            }
        }
        return Dependents(hard, soft)
    }

    override fun unloadPlugin(plugin: Plugin) {
        val proxy = proxy()
        val pm = proxy.pluginManager
        val pluginCl = plugin.javaClass.classLoader

        runCatching { plugin.onDisable() }
        runCatching { pm.unregisterListeners(plugin) }
        runCatching { pm.unregisterCommands(plugin) }
        runCatching { proxy.scheduler.cancel(plugin) }
        // 直接读取内部 service 字段关闭线程池，避免触发 getExecutorService() 懒创建
        plugin.getPropertyOrNull<ExecutorService>("service", remap = false)?.let { runCatching { it.shutdownNow() } }
        pm.getProperty<MutableMap<String, Plugin>>("plugins", remap = false)?.entries?.removeIf { it.value === plugin }
        detachClassLoader(pluginCl)
    }

    override fun loadPlugin(jarFile: File): Plugin {
        val proxy = proxy()
        val pm = proxy.pluginManager
        val desc = readDescription(pm, jarFile)
        val cl = instantiatePluginClassLoader(proxy, pm, desc, jarFile)
        try {
            val mainClass = cl.loadClass(desc.main)
            val instance = mainClass.getDeclaredConstructor().newInstance() as Plugin
            if (instance.proxy == null || instance.description == null) {
                instance.invokeMethod<Void>("init", proxy, desc, remap = false)
            }
            val pluginsMap = pm.getProperty<MutableMap<String, Plugin>>("plugins", remap = false)
                ?: throw IllegalStateException("Cannot access PluginManager.plugins map")
            pluginsMap[desc.name] = instance
            instance.onLoad()
            return instance
        } catch (ex: Throwable) {
            detachClassLoader(cl)
            throw ex
        }
    }

    override fun enablePlugin(plugin: Plugin): Boolean {
        plugin.onEnable()
        return true
    }

    /**
     * 从 `PluginClassloader.allLoaders` 移除并关闭旧类加载器，防止热重载泄漏。
     *
     * @param loader 目标插件类加载器
     */
    private fun detachClassLoader(loader: ClassLoader?) {
        if (loader == null) return
        pluginClassLoaderClass().getPropertyOrNull<MutableCollection<Any>>("allLoaders", isStatic = true, remap = false)?.remove(loader)
        if (loader is Closeable) runCatching { loader.close() }
    }

    /**
     * 从 JAR 中解析 `bungee.yml` 或 `plugin.yml`。
     *
     * @param pm      BungeeCord 插件管理器
     * @param jarFile 插件 JAR 文件
     * @return 解析得到的 [PluginDescription]
     */
    private fun readDescription(pm: PluginManager, jarFile: File): PluginDescription {
        val yaml = pm.getPropertyOrNull<Yaml>("yaml", remap = false) ?: Yaml()
        JarFile(jarFile).use { jar ->
            val entry = jar.getJarEntry("bungee.yml") ?: jar.getJarEntry("plugin.yml")
            ?: throw IllegalArgumentException("Plugin JAR '${jarFile.name}' must contain bungee.yml or plugin.yml")
            jar.getInputStream(entry).use { stream ->
                val desc = yaml.loadAs(stream, PluginDescription::class.java)
                    ?: throw IllegalArgumentException("Failed to parse plugin descriptor in ${jarFile.name}")
                require(!desc.name.isNullOrBlank()) { "Plugin from ${jarFile.name} has no name" }
                require(!desc.main.isNullOrBlank()) { "Plugin from ${jarFile.name} has no main" }
                desc.file = jarFile
                return desc
            }
        }
    }

    /**
     * 兼容各版本 BungeeCord / Waterfall 的 `PluginClassloader` 构造器签名并创建类加载器。
     *
     * @param proxy   代理服务端实例
     * @param pm      插件管理器
     * @param desc    插件描述符
     * @param jarFile 插件 JAR 文件
     * @return 新建的插件类加载器
     */
    private fun instantiatePluginClassLoader(proxy: ProxyServer, pm: PluginManager, desc: PluginDescription, jarFile: File): ClassLoader {
        val url = jarFile.toURI().toURL()
        val loaderClass = pluginClassLoaderClass()
        val ctors = loaderClass.declaredConstructors
        val matchers: List<Pair<List<Class<*>>, () -> Array<Any?>>> = listOf(
            listOf(ProxyServer::class.java, PluginDescription::class.java, File::class.java, ClassLoader::class.java, ClassLoader::class.java) to
                    { arrayOf(proxy, desc, jarFile, Plugin::class.java.classLoader, createLibraryLoader(pm, desc)) },
            listOf(ProxyServer::class.java, PluginDescription::class.java, File::class.java, ClassLoader::class.java) to
                    { arrayOf(proxy, desc, jarFile, createLibraryLoader(pm, desc)) },
            listOf(ProxyServer::class.java, PluginDescription::class.java, Array<URL>::class.java) to
                    { arrayOf(proxy, desc, arrayOf(url)) },
            listOf(Array<URL>::class.java) to
                    { arrayOf(arrayOf(url)) },
        )
        for ((sig, argsSupplier) in matchers) {
            val ctor = ctors.firstOrNull { it.parameterTypes.toList() == sig } ?: continue
            ctor.isAccessible = true
            return ctor.newInstance(*argsSupplier()) as ClassLoader
        }
        throw IllegalStateException("Unsupported BungeeCord PluginClassloader constructors on ${loaderClass.name}")
    }

    /**
     * 调用 BungeeCord `PluginManager.libraryLoader.createLoader(desc)` 构建插件库加载器。
     *
     * @param pm   插件管理器
     * @param desc 插件描述符
     * @return 库类加载器或 `null`
     */
    private fun createLibraryLoader(pm: PluginManager, desc: PluginDescription): ClassLoader? {
        return pm.getPropertyOrNull<Any>("libraryLoader", remap = false)
            ?.invokeMethodOrNull<ClassLoader>("createLoader", desc, remap = false)
    }

    /**
     * 动态加载包级私有的 `net.md_5.bungee.api.plugin.PluginClassloader` 类。
     *
     * @return `PluginClassloader` 类对象
     */
    private fun pluginClassLoaderClass(): Class<*> {
        return Class.forName(PLUGIN_CLASSLOADER_NAME, false, Plugin::class.java.classLoader)
    }

    companion object {

        private const val PLUGIN_CLASSLOADER_NAME = "net.md_5.bungee.api.plugin.PluginClassloader"

        /**
         * 在指定 [ProxyServer] 上执行单个 BungeeCord 插件热重载。
         *
         * @param proxy      BungeeCord 代理服务端实例
         * @param pluginName 目标插件名称
         * @param force      是否忽略硬依赖护栏强制重载
         * @return 热重载执行结果
         */
        @JvmStatic
        @JvmOverloads
        fun reload(proxy: ProxyServer, pluginName: String, force: Boolean = false): DevReloadOutcome {
            return BungeePluginHotReloader(proxy).reload(pluginName, force)
        }
    }
}

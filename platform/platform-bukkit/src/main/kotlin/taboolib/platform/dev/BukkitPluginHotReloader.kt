package taboolib.platform.dev

import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.PluginIdentifiableCommand
import org.bukkit.command.SimpleCommandMap
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.java.JavaPlugin
import org.tabooproject.reflex.Reflex.Companion.getProperty
import org.tabooproject.reflex.Reflex.Companion.getPropertyOrNull
import org.tabooproject.reflex.Reflex.Companion.invokeMethod
import org.tabooproject.reflex.Reflex.Companion.invokeMethodOrNull
import taboolib.common.dev.AbstractPluginReloader
import taboolib.common.dev.DevReloadOutcome
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Bukkit / Paper / Spigot 开发期常规插件热重载器（通过 `META-INF/services/taboolib.common.dev.DevPluginReloader` 注册）。
 *
 * 仅处理平台特有的 Paper `paper-plugin.yml` 护栏、`.paper-remapped` 源 JAR 解包、
 * `PaperPluginInstanceManager` / `SimplePluginManager` 清理与命令树同步；
 * 公共的依赖护栏、共享池保活与计时均由 [AbstractPluginReloader] 统一提供。
 */
class BukkitPluginHotReloader : AbstractPluginReloader<Plugin>() {

    override fun platformId(): String {
        return "bukkit"
    }

    override fun listPluginNames(): List<String> {
        return Bukkit.getPluginManager().plugins.map { it.name }
    }

    override fun checkPrecondition(): String? {
        return if (Bukkit.isPrimaryThread()) null else "Hot reload must run on the primary server thread."
    }

    override fun checkTargetAllowed(plugin: Plugin, resolvedName: String): String? {
        val loader = plugin.javaClass.classLoader
        return if (loader != null && loader.javaClass.name == PAPER_PLUGIN_CL) {
            "Cannot hot-reload Paper native plugin '$resolvedName' (paper-plugin.yml cannot be loaded at runtime)."
        } else {
            null
        }
    }

    override fun checkJarAllowed(jarFile: File, resolvedName: String): String? {
        return if (isPaperNativeOnlyJar(jarFile)) {
            "Cannot hot-reload Paper native plugin '$resolvedName' (JAR only contains paper-plugin.yml)."
        } else {
            null
        }
    }

    override fun findPlugin(name: String): Plugin? {
        val pm = Bukkit.getPluginManager()
        return pm.getPlugin(name) ?: pm.plugins.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    override fun pluginNameOf(plugin: Plugin): String {
        return plugin.name
    }

    override fun pluginVersionOf(plugin: Plugin): String {
        return plugin.description.version
    }

    override fun resolveSourceJar(plugin: Plugin): File? {
        return resolveOriginalJar(plugin)
    }

    override fun findDependents(target: Plugin, resolvedName: String): Dependents {
        val hard = ArrayList<String>()
        val soft = ArrayList<String>()
        for (other in Bukkit.getPluginManager().plugins) {
            if (other === target || !other.isEnabled) continue
            val desc = other.description
            when {
                desc.depend.any { it.equals(resolvedName, ignoreCase = true) } -> hard += other.name
                desc.softDepend.any { it.equals(resolvedName, ignoreCase = true) } -> soft += other.name
            }
        }
        return Dependents(hard, soft)
    }

    override fun unloadPlugin(plugin: Plugin) {
        val pm = Bukkit.getPluginManager()
        val paperPm = resolvePaperPluginManager(pm)
        val pluginCl = plugin.javaClass.classLoader
        val paperMeta = if (paperPm != null) plugin.invokeMethodOrNull<Any>("getPluginMeta", remap = false) else null

        pm.disablePlugin(plugin)
        unregisterResidualCommands(pm, plugin)
        if (paperPm != null) {
            detachPaper(paperPm, plugin, paperMeta, pluginCl)
        } else {
            detachSpigot(pm, plugin, pluginCl)
        }
        if (pluginCl is Closeable) {
            runCatching { pluginCl.close() }
        }
        syncCommands()
    }

    override fun loadPlugin(jarFile: File): Plugin? {
        val pm = Bukkit.getPluginManager()
        val loaded = pm.loadPlugin(jarFile) ?: return null
        // Paper 的 loadPlugin 已触发 onLoad()；仅 Spigot 需显式调用
        if (resolvePaperPluginManager(pm) == null) {
            loaded.onLoad()
        }
        return loaded
    }

    override fun enablePlugin(plugin: Plugin): Boolean {
        Bukkit.getPluginManager().enablePlugin(plugin)
        syncCommands()
        return plugin.isEnabled
    }

    /**
     * 从插件注册表对象（Paper `PaperPluginInstanceManager` 或 Spigot `SimplePluginManager`）
     * 的 `plugins` 列表与 `lookupNames` 索引表中摘除指定插件。
     *
     * @param registry 持有 `plugins` 与 `lookupNames` 字段的注册表实例
     * @param plugin   待摘除的旧插件实例
     */
    private fun detachFromRegistry(registry: Any, plugin: Plugin) {
        registry.getProperty<MutableList<Plugin>>("plugins", remap = false)?.removeIf { it === plugin }
        registry.getProperty<MutableMap<String, Plugin>>("lookupNames", remap = false)?.entries?.removeIf { it.value === plugin }
    }

    /**
     * 从 Paper `PaperPluginInstanceManager`、依赖图与 `PaperClassLoaderStorage` 中摘除旧插件。
     *
     * @param paperPm    Paper 插件管理器实现实例
     * @param plugin     旧插件实例
     * @param pluginMeta Paper `PluginMeta` 实例（用于修剪依赖图）
     * @param pluginCl   旧插件类加载器
     */
    private fun detachPaper(paperPm: Any, plugin: Plugin, pluginMeta: Any?, pluginCl: ClassLoader?) {
        val instanceManager = paperPm.getProperty<Any>("instanceManager", remap = false) ?: return
        detachFromRegistry(instanceManager, plugin)
        if (pluginMeta != null) {
            instanceManager.getPropertyOrNull<Any>("dependencyTree", remap = false)
                ?.invokeMethodOrNull<Any>("remove", pluginMeta, remap = false)
        }
        if (pluginCl != null) {
            runCatching {
                val configuredType = Class.forName(PAPER_CONFIGURED_CL, false, paperPm.javaClass.classLoader)
                if (configuredType.isInstance(pluginCl)) {
                    val storageType = Class.forName(PAPER_CL_STORAGE, false, paperPm.javaClass.classLoader)
                    storageType.invokeMethodOrNull<Any>("instance", isStatic = true, remap = false)
                        ?.invokeMethodOrNull<Any>("unregisterClassloader", pluginCl, remap = false)
                }
            }
        }
    }

    /**
     * 从 Spigot `SimplePluginManager` 与 `JavaPluginLoader` 全局缓存中摘除旧插件。
     *
     * @param pm       Spigot 插件管理器
     * @param plugin   旧插件实例
     * @param pluginCl 旧插件类加载器
     */
    private fun detachSpigot(pm: PluginManager, plugin: Plugin, pluginCl: ClassLoader?) {
        detachFromRegistry(pm, plugin)
        if (pluginCl == null) return
        pluginCl.getPropertyOrNull<Any>("loader", remap = false)?.let { loader ->
            loader.getPropertyOrNull<MutableCollection<Any>>("loaders", remap = false)?.removeIf { it === pluginCl }
            loader.getPropertyOrNull<MutableMap<String, Class<*>>>("classes", remap = false)?.entries?.removeIf {
                it.value.classLoader === pluginCl
            }
        }
        (pluginCl.getPropertyOrNull<Any>("classes", findToParent = false, remap = false) as? MutableMap<*, *>)?.clear()
    }

    /**
     * 清理 `plugin.yml` 声明并仍残留在 `SimpleCommandMap.knownCommands` 中的旧插件命令。
     *
     * @param pm     插件管理器
     * @param plugin 旧插件实例
     */
    private fun unregisterResidualCommands(pm: PluginManager, plugin: Plugin) {
        val commandMap = pm.getPropertyOrNull<SimpleCommandMap>("commandMap", remap = false)
            ?: Bukkit.getServer().invokeMethodOrNull<SimpleCommandMap>("getCommandMap", remap = false)
            ?: return
        val known = commandMap.getProperty<MutableMap<String, Command>>("knownCommands", remap = false) ?: return
        val removed = ArrayList<Command>()
        val it = known.entries.iterator()
        while (it.hasNext()) {
            val cmd = it.next().value
            if (cmd is PluginIdentifiableCommand && cmd.plugin === plugin) {
                it.remove()
                removed += cmd
            }
        }
        removed.forEach { cmd -> runCatching { cmd.unregister(commandMap) } }
    }

    /**
     * 触发服务端命令树同步并刷新在线玩家 Brigadier 命令补全树（旧版服务端无此方法时静默跳过）。
     */
    private fun syncCommands() {
        val server = Bukkit.getServer()
        server.invokeMethodOrNull<Void>("syncCommands", remap = false)
        Bukkit.getOnlinePlayers().forEach { it.invokeMethodOrNull<Void>("updateCommands", remap = false) }
    }

    /**
     * 定位 Paper `PaperPluginManagerImpl` 实例（支持直接实现与外层代理字段两种结构）。
     *
     * @param pm Bukkit 插件管理器
     * @return Paper 插件管理器实例，非 Paper 服务端返回 `null`
     */
    private fun resolvePaperPluginManager(pm: PluginManager): Any? {
        if (pm.javaClass.name == PAPER_PM_IMPL) return pm
        return pm.getPropertyOrNull<Any>("paperPluginManager", remap = false)?.takeIf { it.javaClass.name == PAPER_PM_IMPL }
    }

    /**
     * 检查 JAR 是否为仅含 `paper-plugin.yml`、无 `plugin.yml` 的 Paper 原生插件包。
     *
     * @param jarFile 磁盘 JAR 文件
     * @return 仅含 `paper-plugin.yml` 时返回 `true`
     */
    private fun isPaperNativeOnlyJar(jarFile: File): Boolean {
        return runCatching {
            ZipFile(jarFile).use { zip ->
                zip.getEntry("paper-plugin.yml") != null && zip.getEntry("plugin.yml") == null
            }
        }.getOrDefault(false)
    }

    companion object {

        private const val PAPER_PLUGIN_CL = "io.papermc.paper.plugin.entrypoint.classloader.PaperPluginClassLoader"
        private const val PAPER_PM_IMPL = "io.papermc.paper.plugin.manager.PaperPluginManagerImpl"
        private const val PAPER_CONFIGURED_CL = "io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader"
        private const val PAPER_CL_STORAGE = "io.papermc.paper.plugin.provider.classloader.PaperClassLoaderStorage"

        /** 默认单例，供静态便捷入口复用。 */
        private val INSTANCE = BukkitPluginHotReloader()

        /** 已解包的原始磁盘 JAR 记忆表（仅存 `name -> File`，不持有 `Plugin` 或 `ClassLoader` 引用）。 */
        private val knownSourceJars = ConcurrentHashMap<String, File>()

        /**
         * 在服务端主线程执行单插件热重载。
         *
         * @param pluginName 目标插件名称
         * @param force      是否忽略硬依赖护栏强制重载
         * @return 热重载执行结果
         */
        fun reload(pluginName: String, force: Boolean = false): DevReloadOutcome {
            return INSTANCE.reload(pluginName, force)
        }

        /**
         * 解析 Bukkit 插件对应的原始磁盘 JAR；若运行路径位于 Paper `.paper-remapped` 下则自动还原至 `plugins/<name>.jar`。
         *
         * @param plugin 目标 Bukkit 插件实例
         * @return 原始磁盘 JAR 文件或 `null`
         */
        internal fun resolveOriginalJar(plugin: Plugin): File? {
            var file = if (plugin is JavaPlugin) {
                plugin.invokeMethod<File>("getFile", remap = false)
            } else {
                null
            }
            if (file == null || !file.exists()) {
                file = resolveCodeSourceFile(plugin)
            }
            if (file == null) return null

            val remappedRoot = findPaperRemappedAncestor(file)
            if (remappedRoot != null) {
                val key = plugin.name.lowercase()
                knownSourceJars[key]?.takeIf { it.isFile }?.let { return it }
                val pluginsDir = remappedRoot.parentFile
                if (pluginsDir != null && pluginsDir.isDirectory) {
                    val direct = File(pluginsDir, file.name).takeIf { it.isFile }
                    val resolved = direct ?: findPluginJarByName(pluginsDir, plugin.name)
                    if (resolved != null) {
                        knownSourceJars[key] = resolved
                        return resolved
                    }
                }
            }
            knownSourceJars[plugin.name.lowercase()] = file
            return file
        }

        /**
         * 向上查找路径中的 `.paper-remapped` 目录。
         *
         * @param file 插件当前 JAR 文件
         * @return `.paper-remapped` 目录或 `null`
         */
        private fun findPaperRemappedAncestor(file: File): File? {
            var cur = file.parentFile
            while (cur != null) {
                if (cur.name == ".paper-remapped") return cur
                cur = cur.parentFile
            }
            return null
        }

        /**
         * 扫描插件目录中 `plugin.yml` 声明的 `name`，反查与 `pluginName` 匹配的原始 JAR。
         *
         * @param pluginsDir 插件目录
         * @param pluginName 目标插件名称
         * @return 匹配的 JAR 文件或 `null`
         */
        private fun findPluginJarByName(pluginsDir: File, pluginName: String): File? {
            val jars = pluginsDir.listFiles { f -> f.isFile && f.name.endsWith(".jar", ignoreCase = true) } ?: return null
            for (jar in jars) {
                val declaredName = runCatching {
                    ZipFile(jar).use { zip ->
                        val entry = zip.getEntry("plugin.yml") ?: return@use null
                        zip.getInputStream(entry).use { PluginDescriptionFile(it).name }
                    }
                }.getOrNull()
                if (declaredName != null && declaredName.equals(pluginName, ignoreCase = true)) {
                    return jar
                }
            }
            return null
        }
    }
}

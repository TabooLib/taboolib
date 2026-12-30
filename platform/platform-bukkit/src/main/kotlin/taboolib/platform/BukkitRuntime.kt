package taboolib.platform

import org.bukkit.Bukkit
import org.bukkit.generator.BiomeProvider
import org.bukkit.generator.ChunkGenerator
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.java.JavaPlugin
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.BasicPlatformSession
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformServices
import taboolib.common.runtime.*
import taboolib.common.runtime.platform.PlatformPluginDescriptor
import taboolib.common.runtime.platform.PlatformProvider
import taboolib.common.runtime.platform.PlatformSession
import java.io.File
import java.net.JarURLConnection
import java.util.jar.JarFile

/**
 * TabooLib 6.5/7.0 Bukkit 平台共享运行时装配器（通过 {@code META-INF/services/taboolib.common.runtime.platform.PlatformProvider} 暴露给极薄入口桥）。
 */
class BukkitRuntime : PlatformProvider {

    override fun platformId(): String {
        return "bukkit"
    }

    override fun isNativePluginPresent(pluginName: String): Boolean {
        return runCatching { Bukkit.getPluginManager()?.getPlugin(pluginName) != null }.getOrDefault(false)
    }

    override fun resolveNativePluginClassLoader(pluginName: String): ClassLoader? {
        return runCatching { Bukkit.getPluginManager()?.getPlugin(pluginName)?.javaClass?.classLoader }.getOrNull()
    }

    override fun readPluginDescriptor(jarFile: File): PlatformPluginDescriptor? {
        JarFile(jarFile).use { jar ->
            val entry = jar.getJarEntry("plugin.yml") ?: return null
            jar.getInputStream(entry).use { input ->
                val desc = PluginDescriptionFile(input)
                return PlatformPluginDescriptor(
                    desc.name,
                    desc.version,
                    desc.main,
                    desc.depend,
                    desc.softDepend,
                    desc.description
                )
            }
        }
    }

    override fun open(context: PluginContext): PlatformSession {
        val nativePlugin = context.nativePlugin
        val bukkitPlugin =
            nativePlugin as? Plugin ?: throw IllegalArgumentException("Expected org.bukkit.plugin.Plugin, got ${nativePlugin?.javaClass?.name}")
        if (context.jarFile == null) {
            resolvePluginSource(bukkitPlugin)?.let { context.jarFile(it) }
        }
        require(context.jarFile != null && context.jarFile.exists()) {
            "Cannot resolve valid plugin jarFile/codeSource for plugin '${context.pluginId}' (${bukkitPlugin.javaClass.name}); " + "pass an explicit jarFile or ensure the plugin main class has a file-backed CodeSource."
        }
        val session = bindServices(context, bukkitPlugin)
        context.putIfAbsent(PlatformProvider.CONTEXT_KEY, this)
        try {
            val resolvedPluginPkg = context.pluginPackage?.trim()?.removeSuffix(".")?.takeIf { it.isNotEmpty() } ?: if (context.isChild) {
                null
            } else {
                val candidate = runCatching { bukkitPlugin.description.main }.getOrNull()?.takeIf { it.isNotBlank() } ?: bukkitPlugin.javaClass.name
                val dotIdx = candidate.lastIndexOf('.')
                if (dotIdx > 0) {
                    val pkg = candidate.substring(0, dotIdx)
                    if (pkg.endsWith(".boot")) pkg.removeSuffix(".boot") else pkg
                } else {
                    null
                }
            }
            ContextInitializer.runAll(context, resolvedPluginPkg, context.pluginClassLoader)
            return session
        } catch (t: Throwable) {
            try {
                session.close()
            } catch (suppressed: Throwable) {
                t.addSuppressed(suppressed)
            }
            throw t
        }
    }

    /**
     * 单个 Bukkit 插件在共享核中的强类型运行时会话，继承 {@link BasicPlatformSession} 统一驱动生命周期。
     */
    class BukkitSession(
        private val ctx: PluginContext,
        val nativePlugin: Plugin,
        val io: BukkitIO,
        val executor: BukkitExecutor,
        val listener: BukkitListener,
        val command: BukkitCommand,
        val adapter: BukkitAdapter,
    ) : BasicPlatformSession(ctx, { task ->
        if (Folia.isFolia) {
            FoliaExecutor.ASYNC_SCHEDULER.runNow(nativePlugin) { task.run() }
        } else {
            Bukkit.getScheduler().runTask(nativePlugin, task)
        }
    }) {

        init {
            RuntimeDiagnostics.bind(ctx, { executor.taskCount }, { listener.listenerCount })
        }

        fun bindTabooPlugin(plugin: taboolib.common.platform.Plugin) {
            taboolib.common.platform.Plugin.setInstance(plugin, ctx)
        }

        override fun lifeCycle(stage: LifeCycle) {
            when (stage) {
                LifeCycle.CONST -> {
                    if (!ctx.isChild) {
                        runCatching { IllegalAccess.inject(ctx) }
                    }
                    super.lifeCycle(stage)
                }
                LifeCycle.ENABLE -> {
                    if (!ctx.isChild) {
                        runCatching { IllegalAccess.inject(ctx) }
                    }
                    super.lifeCycle(stage)
                }
                else -> super.lifeCycle(stage)
            }
        }

        fun getDefaultWorldGenerator(worldName: String, id: String?): ChunkGenerator? {
            val plugin = taboolib.common.platform.Plugin.getInstance(ctx)
            return if (plugin is BukkitWorldGenerator) {
                ScopedContext.callWith(ctx) { plugin.getDefaultWorldGenerator(worldName, id) }
            } else {
                null
            }
        }

        fun getDefaultBiomeProvider(worldName: String, id: String?): BiomeProvider? {
            val plugin = taboolib.common.platform.Plugin.getInstance(ctx)
            return if (plugin is BukkitBiomeProvider) {
                ScopedContext.callWith(ctx) { plugin.getDefaultBiomeProvider(worldName, id) }
            } else {
                null
            }
        }

        override fun invokeHook(hookName: String, vararg args: Any?): Any? {
            return when (hookName) {
                "worldGenerator" -> getDefaultWorldGenerator(args[0] as String, args[1] as? String)
                "biomeProvider" -> getDefaultBiomeProvider(args[0] as String, args[1] as? String)
                else -> null
            }
        }
    }

    companion object {

        @JvmStatic
        @JvmOverloads
        fun createSession(
            nativePlugin: Plugin,
            pluginId: String = nativePlugin.description.name,
            pluginVersion: String = nativePlugin.description.version,
            dataFolder: File? = nativePlugin.dataFolder,
            jarFile: File? = null,
            pluginClassLoader: ClassLoader = nativePlugin.javaClass.classLoader,
            parentContext: PluginContext? = null,
        ): BukkitSession {
            val resolvedJar = jarFile ?: resolvePluginSource(nativePlugin)
            require(resolvedJar != null && resolvedJar.exists()) {
                "Cannot resolve valid plugin jarFile/codeSource for plugin '$pluginId' (${nativePlugin.javaClass.name}); " + "pass an explicit jarFile or ensure the plugin main class has a file-backed CodeSource."
            }
            val ctx = PluginContext(
                pluginId, pluginVersion, dataFolder, resolvedJar, pluginClassLoader, nativePlugin, parentContext
            )
            return bindServices(ctx, nativePlugin)
        }

        @JvmStatic
        @JvmOverloads
        fun createAndAttach(
            nativePlugin: Plugin,
            pluginId: String,
            pluginVersion: String,
            dataFolder: File?,
            jarFile: File?,
            pluginClassLoader: ClassLoader,
            pluginPackage: String?,
            parentContext: PluginContext? = null,
        ): BukkitSession {
            val ctx = PluginContext(nativePlugin, pluginId, pluginClassLoader)
                .pluginVersion(pluginVersion)
                .dataFolder(dataFolder)
                .jarFile(jarFile)
                .pluginPackage(pluginPackage)
                .parent(parentContext)
            return BukkitRuntime().open(ctx) as BukkitSession
        }

        private fun resolvePluginSource(nativePlugin: Plugin): File? {
            if (nativePlugin is JavaPlugin) {
                runCatching {
                    val method = JavaPlugin::class.java.getDeclaredMethod("getFile")
                    method.isAccessible = true
                    val file = method.invoke(nativePlugin) as? File
                    if (file != null && file.exists()) {
                        return file
                    }
                }
            }
            val location = runCatching { nativePlugin.javaClass.protectionDomain?.codeSource?.location }.getOrNull() ?: return null
            return runCatching {
                val file = try {
                    File(location.toURI())
                } catch (_: IllegalArgumentException) {
                    File((location.openConnection() as JarURLConnection).jarFileURL.toURI())
                }
                if (file.exists()) file else null
            }.getOrNull()
        }

        @JvmStatic
        fun bindServices(ctx: PluginContext, nativePlugin: Plugin): BukkitSession {
            val io = BukkitIO(ctx)
            val executor = BukkitExecutor(ctx)
            val listener = BukkitListener(ctx)
            val command = BukkitCommand(ctx)
            val adapter = BukkitAdapter.INSTANCE

            PlatformFactory.bindPlatform(
                ctx,
                PlatformServices(
                    io = io,
                    executor = executor,
                    listener = listener,
                    command = command,
                    adapter = adapter,
                ),
                sharedAdapter = true,
            )

            return BukkitSession(ctx, nativePlugin, io, executor, listener, command, adapter)
        }
    }
}

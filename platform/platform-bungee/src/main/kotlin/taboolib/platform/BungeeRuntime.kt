package taboolib.platform

import net.md_5.bungee.api.ProxyServer
import net.md_5.bungee.api.plugin.Plugin
import net.md_5.bungee.api.plugin.PluginDescription
import org.yaml.snakeyaml.Yaml
import taboolib.common.TabooLib
import taboolib.common.platform.BasicPlatformSession
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformServices
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.RuntimeDiagnostics
import taboolib.common.runtime.platform.PlatformPluginDescriptor
import taboolib.common.runtime.platform.PlatformProvider
import taboolib.common.runtime.platform.PlatformSession
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile

/**
 * TabooLib BungeeCord 平台共享运行时装配器（通过 {@code PlatformProvider} SPI 暴露给极薄入口桥）。
 */
class BungeeRuntime : PlatformProvider {

    override fun platformId(): String {
        return "bungee"
    }

    override fun isNativePluginPresent(pluginName: String): Boolean {
        return runCatching { ProxyServer.getInstance()?.pluginManager?.getPlugin(pluginName) != null }.getOrDefault(false)
    }

    override fun resolveNativePluginClassLoader(pluginName: String): ClassLoader? {
        return runCatching { ProxyServer.getInstance()?.pluginManager?.getPlugin(pluginName)?.javaClass?.classLoader }.getOrNull()
    }

    override fun readPluginDescriptor(jarFile: File): PlatformPluginDescriptor? {
        JarFile(jarFile).use { jar ->
            val entry = jar.getJarEntry("bungee.yml") ?: jar.getJarEntry("plugin.yml") ?: return null
            jar.getInputStream(entry).use { input ->
                val desc = Yaml().loadAs(input, PluginDescription::class.java) ?: return null
                return PlatformPluginDescriptor(
                    desc.name,
                    desc.version,
                    desc.main,
                    desc.depends?.toList().orEmpty(),
                    desc.softDepends?.toList().orEmpty(),
                    desc.description
                )
            }
        }
    }

    override fun open(context: PluginContext): PlatformSession {
        val nativePlugin = context.nativePlugin
        val bungeePlugin = nativePlugin as? Plugin
            ?: throw IllegalArgumentException("Expected net.md_5.bungee.api.plugin.Plugin, got ${nativePlugin?.javaClass?.name}")
        val ctx = context
        ctx.putIfAbsent(PlatformProvider.CONTEXT_KEY, this)
        val executor = BungeeExecutor(ctx)
        val listener = BungeeListener(ctx)
        RuntimeDiagnostics.bind(ctx, { executor.taskCount }, { listener.listenerCount })
        PlatformFactory.bindPlatform(
            ctx,
            PlatformServices(
                io = BungeeIO(ctx),
                executor = executor,
                listener = listener,
                command = BungeeCommand(ctx),
                adapter = BungeeAdapter.INSTANCE,
            ),
            sharedAdapter = true,
        )

        return BasicPlatformSession(ctx) { task ->
            val proxy = bungeePlugin.proxy ?: ProxyServer.getInstance()
            if (proxy != null) {
                proxy.scheduler.schedule(bungeePlugin, task, 0, TimeUnit.MILLISECONDS)
            } else {
                task.run()
            }
        }
    }

    companion object {

        @JvmStatic
        fun nativePlugin(ctx: PluginContext = TabooLib.activeContext()): Plugin {
            val native = ctx.nativePlugin
            if (native is Plugin) {
                return native
            }
            throw IllegalStateException("PluginContext '${ctx.pluginId}' is not bound to a BungeeCord Plugin (closed=${ctx.isClosed}).")
        }

        @JvmStatic
        fun proxyServer(ctx: PluginContext? = TabooLib.activeContextOrNull()): ProxyServer {
            val fromCtx = (ctx?.nativePlugin as? Plugin)?.proxy
            if (fromCtx != null) {
                return fromCtx
            }
            return ProxyServer.getInstance()
                ?: throw IllegalStateException("BungeeCord ProxyServer is not available.")
        }
    }
}

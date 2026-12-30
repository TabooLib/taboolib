package taboolib.platform

import net.afyer.afybroker.server.Broker
import net.afyer.afybroker.server.BrokerServer
import net.afyer.afybroker.server.plugin.Plugin
import net.afyer.afybroker.server.plugin.PluginDescription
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
 * TabooLib AfyBroker 平台共享运行时装配器（通过 {@code PlatformProvider} SPI 暴露给极薄入口桥）。
 */
class AfyBrokerRuntime : PlatformProvider {

    override fun platformId(): String {
        return "afybroker"
    }

    override fun isNativePluginPresent(pluginName: String): Boolean {
        return runCatching { Broker.getServer()?.pluginManager?.getPlugin(pluginName) != null }.getOrDefault(false)
    }

    override fun resolveNativePluginClassLoader(pluginName: String): ClassLoader? {
        return runCatching { Broker.getServer()?.pluginManager?.getPlugin(pluginName)?.javaClass?.classLoader }.getOrNull()
    }

    override fun readPluginDescriptor(jarFile: File): PlatformPluginDescriptor? {
        JarFile(jarFile).use { jar ->
            val entry = jar.getJarEntry("broker.yml") ?: jar.getJarEntry("plugin.yml") ?: return null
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
        val brokerPlugin = nativePlugin as? Plugin
            ?: throw IllegalArgumentException("Expected net.afyer.afybroker.server.plugin.Plugin, got ${nativePlugin?.javaClass?.name}")
        val ctx = context
        ctx.putIfAbsent(PlatformProvider.CONTEXT_KEY, this)
        val executor = AfyBrokerExecutor(ctx)
        val listener = AfyBrokerListener(ctx)
        RuntimeDiagnostics.bind(ctx, { executor.taskCount }, { listener.listenerCount })
        PlatformFactory.bindPlatform(
            ctx,
            PlatformServices(
                io = AfyBrokerIO(ctx),
                executor = executor,
                listener = listener,
                command = AfyBrokerCommand(ctx),
                adapter = AfyBrokerAdapter.INSTANCE,
            ),
            sharedAdapter = true,
        )

        return BasicPlatformSession(ctx) { task ->
            val server = brokerPlugin.server ?: Broker.getServer()
            if (server != null) {
                server.scheduler.schedule(brokerPlugin, task, 0, TimeUnit.MILLISECONDS)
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
            throw IllegalStateException("PluginContext '${ctx.pluginId}' is not bound to an AfyBroker Plugin (closed=${ctx.isClosed}).")
        }

        @JvmStatic
        fun brokerServer(ctx: PluginContext? = TabooLib.activeContextOrNull()): BrokerServer {
            val fromCtx = (ctx?.nativePlugin as? Plugin)?.server
            if (fromCtx != null) {
                return fromCtx
            }
            return Broker.getServer()
                ?: throw IllegalStateException("AfyBroker BrokerServer is not available.")
        }
    }
}

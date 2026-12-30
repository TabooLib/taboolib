package taboolib.platform

import com.google.gson.JsonParser
import com.velocitypowered.api.proxy.ProxyServer
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import taboolib.common.TabooLib
import taboolib.common.platform.BasicPlatformSession
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformServices
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.RuntimeDiagnostics
import taboolib.common.runtime.platform.PlatformPluginDescriptor
import taboolib.common.runtime.platform.PlatformProvider
import taboolib.common.runtime.platform.PlatformSession
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.jar.JarFile

/**
 * TabooLib Velocity 平台共享运行时装配器（通过 {@code PlatformProvider} SPI 暴露给极薄入口桥）。
 * <p>
 * 每个插件的 {@code VelocityPlugin} 入口壳会被重定位到 {@code <pluginPkg>.boot.VelocityPlugin}，
 * 因此严禁将 {@code request.nativePlugin} 强转为共享核里的 {@code taboolib.platform.VelocityPlugin}，
 * 统一通过无包名依赖的 {@link VelocityHost} 提取 {@link ProxyServer} / {@link Logger} / {@link Path} 并绑定到 {@link PluginContext}。
 */
class VelocityRuntime : PlatformProvider {

    data class VelocityHost(
        val server: ProxyServer,
        val logger: Logger,
        val configDirectory: Path?,
    )

    override fun platformId(): String {
        return "velocity"
    }

    override fun isNativePluginPresent(pluginName: String): Boolean {
        return runCatching {
            lastProxyServer?.pluginManager?.getPlugin(pluginName.lowercase())?.isPresent == true
        }.getOrDefault(false)
    }

    override fun resolveNativePluginClassLoader(pluginName: String): ClassLoader? {
        return runCatching {
            lastProxyServer?.pluginManager?.getPlugin(pluginName.lowercase())?.orElse(null)?.instance?.orElse(null)?.javaClass?.classLoader
        }.getOrNull()
    }

    override fun readPluginDescriptor(jarFile: File): PlatformPluginDescriptor? {
        JarFile(jarFile).use { jar ->
            val entry = jar.getJarEntry("velocity-plugin.json") ?: return null
            jar.getInputStream(entry).use { input ->
                val obj = InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
                    @Suppress("DEPRECATION")
                    JsonParser().parse(reader).asJsonObject
                }
                val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asString
                val version = obj.get("version")?.takeIf { !it.isJsonNull }?.asString
                val main = obj.get("main")?.takeIf { !it.isJsonNull }?.asString
                val description = obj.get("description")?.takeIf { !it.isJsonNull }?.asString
                val depends = ArrayList<String>()
                val softDepends = ArrayList<String>()
                val depsArr = obj.getAsJsonArray("dependencies")
                if (depsArr != null) {
                    for (el in depsArr) {
                        if (!el.isJsonObject) continue
                        val depObj = el.asJsonObject
                        val depId = depObj.get("id")?.takeIf { !it.isJsonNull }?.asString ?: continue
                        val optional = depObj.get("optional")?.takeIf { !it.isJsonNull }?.asBoolean == true
                        if (optional) softDepends += depId else depends += depId
                    }
                }
                return PlatformPluginDescriptor(id, version, main, depends, softDepends, description)
            }
        }
    }

    override fun open(context: PluginContext): PlatformSession {
        val nativePlugin = context.nativePlugin
            ?: throw IllegalArgumentException("Expected Velocity plugin instance, got null")
        val host = extractHost(nativePlugin, context.pluginId)
        lastProxyServer = host.server

        val ctx = context
        ctx.putIfAbsent(PlatformProvider.CONTEXT_KEY, this)
        ctx.put(HOST_KEY, host)

        val executor = VelocityExecutor(ctx)
        val listener = VelocityListener(ctx)
        RuntimeDiagnostics.bind(ctx, { executor.taskCount }, { listener.listenerCount })
        PlatformFactory.bindPlatform(
            ctx,
            PlatformServices(
                io = VelocityIO(ctx),
                executor = executor,
                listener = listener,
                command = VelocityCommand(ctx),
                adapter = VelocityAdapter.INSTANCE,
            ),
            sharedAdapter = true,
        )

        return BasicPlatformSession(ctx) { task ->
            host.server.scheduler.buildTask(nativePlugin, task).schedule()
        }
    }

    companion object {

        private val HOST_KEY = ContextKey.of<VelocityHost>("VelocityRuntime.host")

        @Volatile
        private var lastProxyServer: ProxyServer? = null

        @JvmStatic
        fun host(ctx: PluginContext = TabooLib.activeContext()): VelocityHost {
            ctx.get(HOST_KEY)?.let { return it }
            val native = ctx.nativePlugin
                ?: throw IllegalStateException("PluginContext '${ctx.pluginId}' is not bound to a Velocity plugin (closed=${ctx.isClosed}).")
            val extracted = extractHost(native, ctx.pluginId)
            ctx.put(HOST_KEY, extracted)
            lastProxyServer = extracted.server
            return extracted
        }

        @JvmStatic
        fun nativePlugin(ctx: PluginContext = TabooLib.activeContext()): Any {
            return ctx.nativePlugin
                ?: throw IllegalStateException("PluginContext '${ctx.pluginId}' is not bound to a Velocity plugin (closed=${ctx.isClosed}).")
        }

        @JvmStatic
        fun proxyServer(ctx: PluginContext? = TabooLib.activeContextOrNull()): ProxyServer {
            if (ctx != null) {
                ctx.get(HOST_KEY)?.let { return it.server }
                val native = ctx.nativePlugin
                if (native != null) {
                    return host(ctx).server
                }
            }
            return lastProxyServer
                ?: throw IllegalStateException("Velocity ProxyServer is not available.")
        }

        private fun extractHost(nativePlugin: Any, pluginId: String): VelocityHost {
            val server = readProperty<ProxyServer>(nativePlugin, "getServer", "server")
                ?: throw IllegalArgumentException(
                    "Expected Velocity plugin exposing getServer(): ProxyServer, got ${nativePlugin.javaClass.name}"
                )
            val logger = readProperty<Logger>(nativePlugin, "getLogger", "logger")
                ?: LoggerFactory.getLogger(pluginId.ifEmpty { nativePlugin.javaClass.simpleName })
            val configDir = readProperty<Path>(nativePlugin, "getConfigDirectory", "configDirectory")
            return VelocityHost(server, logger, configDir)
        }

        private inline fun <reified T> readProperty(target: Any, getter: String, field: String): T? {
            runCatching {
                val m = target.javaClass.getMethod(getter)
                m.isAccessible = true
                val v = m.invoke(target)
                if (v is T) return v
            }
            var cls: Class<*>? = target.javaClass
            while (cls != null && cls != Any::class.java) {
                try {
                    val f = cls.getDeclaredField(field)
                    f.isAccessible = true
                    val v = f.get(target)
                    if (v is T) return v
                } catch (_: NoSuchFieldException) {
                    cls = cls.superclass
                } catch (_: Throwable) {
                    return null
                }
            }
            return null
        }
    }
}

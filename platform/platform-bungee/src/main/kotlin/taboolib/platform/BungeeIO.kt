package taboolib.platform

import net.md_5.bungee.api.ProxyServer
import net.md_5.bungee.api.plugin.Plugin as BungeeNativePlugin
import taboolib.common.TabooLib
import taboolib.common.io.newFile
import taboolib.common.platform.Plugin
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.PluginContext
import java.io.File
import java.util.logging.Logger

/**
 * TabooLib
 * taboolib.platform.BungeeIO
 */
class BungeeIO(private val context: PluginContext) : PlatformIO {

    constructor() : this(TabooLib.activeContext())

    val plugin: BungeeNativePlugin
        get() = BungeeRuntime.nativePlugin(context)

    private val logger: Logger
        get() = runCatching { plugin.logger }.getOrNull() ?: Logger.getAnonymousLogger()

    override val pluginId: String
        get() = context.pluginId.ifEmpty { runCatching { plugin.description.name }.getOrDefault("unknown") }

    override val pluginVersion: String
        get() = context.pluginVersion.ifEmpty { runCatching { plugin.description.version }.getOrDefault("0.0.0") }

    override val isPrimaryThread: Boolean
        get() = true

    @Suppress("UNCHECKED_CAST")
    override fun <T> server(): T {
        return BungeeRuntime.proxyServer(context) as T
    }

    override fun info(vararg message: Any?) {
        message.filterNotNull().forEach { logger.info(it.toString()) }
    }

    override fun severe(vararg message: Any?) {
        message.filterNotNull().forEach { logger.severe(it.toString()) }
    }

    override fun warning(vararg message: Any?) {
        message.filterNotNull().forEach { logger.warning(it.toString()) }
    }

    override fun releaseResourceFile(source: String, target: String, replace: Boolean): File {
        val file = File(getDataFolder(), target)
        if (file.exists() && !replace) {
            return file
        }
        val stream = context.pluginClassLoader?.getResourceAsStream(source)
            ?: javaClass.classLoader.getResourceAsStream(source)
            ?: error("resource not found: $source")
        stream.use { newFile(file).writeBytes(it.readBytes()) }
        return file
    }

    override fun getJarFile(): File {
        return Plugin.getInstance(context)?.nativeJarFile()
            ?: context.jarFile
            ?: plugin.file
    }

    override fun getDataFolder(): File {
        return Plugin.getInstance(context)?.nativeDataFolder()
            ?: context.dataFolder
            ?: plugin.dataFolder
    }

    override fun getPlatformData(): Map<String, Any> {
        val proxy: ProxyServer = BungeeRuntime.proxyServer(context)
        return mapOf(
            "managedServers" to proxy.servers.size,
            "onlineMode" to if (proxy.config.isOnlineMode) 1 else 0,
            "bungeecordVersion" to proxy.version,
        )
    }
}

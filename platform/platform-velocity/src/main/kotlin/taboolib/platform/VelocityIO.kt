package taboolib.platform

import com.velocitypowered.api.plugin.Plugin
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import taboolib.common.TabooLib
import taboolib.common.io.newFile
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.PluginContext
import java.io.File

/**
 * TabooLib
 * taboolib.platform.VelocityIO
 */
class VelocityIO(private val context: PluginContext) : PlatformIO {

    constructor() : this(TabooLib.activeContext())

    private val logger: Logger
        get() = runCatching { VelocityRuntime.host(context).logger }.getOrNull()
            ?: LoggerFactory.getLogger("Anonymous")

    override val pluginId: String
        get() {
            if (context.pluginId.isNotEmpty()) return context.pluginId
            return context.nativePlugin?.javaClass?.getAnnotation(Plugin::class.java)?.id ?: "unknown"
        }

    override val pluginVersion: String
        get() {
            if (context.pluginVersion.isNotEmpty()) return context.pluginVersion
            return context.nativePlugin?.javaClass?.getAnnotation(Plugin::class.java)?.version ?: "0.0.0"
        }

    override val isPrimaryThread: Boolean
        get() = true

    @Suppress("UNCHECKED_CAST")
    override fun <T> server(): T {
        return VelocityRuntime.host(context).server as T
    }

    override fun info(vararg message: Any?) {
        message.filterNotNull().forEach { logger.info(it.toString()) }
    }

    override fun severe(vararg message: Any?) {
        message.filterNotNull().forEach { logger.error(it.toString()) }
    }

    override fun warning(vararg message: Any?) {
        message.filterNotNull().forEach { logger.warn(it.toString()) }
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
        return taboolib.common.platform.Plugin.getInstance(context)?.nativeJarFile()
            ?: context.jarFile
            ?: File(VelocityRuntime.nativePlugin(context).javaClass.protectionDomain.codeSource.location.toURI())
    }

    override fun getDataFolder(): File {
        return taboolib.common.platform.Plugin.getInstance(context)?.nativeDataFolder()
            ?: context.dataFolder
            ?: VelocityRuntime.host(context).configDirectory?.toFile()
            ?: File("plugins", pluginId)
    }

    override fun getPlatformData(): Map<String, Any> {
        val server = VelocityRuntime.host(context).server
        return mapOf(
            "managedServers" to server.allServers.size,
            "onlineMode" to if (server.configuration.isOnlineMode) 1 else 0,
            "velocityVersionVersion" to server.version.version,
            "velocityVersionName" to server.version.name,
            "velocityVersionVendor" to server.version.vendor,
        )
    }
}

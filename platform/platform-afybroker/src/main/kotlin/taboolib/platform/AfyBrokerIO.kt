package taboolib.platform

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import taboolib.common.TabooLib
import taboolib.common.io.newFile
import taboolib.common.platform.Plugin
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.PluginContext
import java.io.File

/**
 * TabooLib
 * taboolib.platform.AfyBrokerIO
 *
 * @author Ling556
 * @since 2024/5/09 23:51
 */
class AfyBrokerIO(private val context: PluginContext) : PlatformIO {

    constructor() : this(TabooLib.activeContext())

    private val logger: Logger by lazy {
        LoggerFactory.getLogger(pluginId)
    }

    override val pluginId: String
        get() = (context.nativePlugin as? net.afyer.afybroker.server.plugin.Plugin)?.description?.name ?: context.pluginId

    override val pluginVersion: String
        get() = (context.nativePlugin as? net.afyer.afybroker.server.plugin.Plugin)?.description?.version ?: context.pluginVersion

    override val isPrimaryThread: Boolean
        get() = true

    @Suppress("UNCHECKED_CAST")
    override fun <T> server(): T {
        return AfyBrokerRuntime.brokerServer(context) as T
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
        val bytes = (context.pluginClassLoader?.getResourceAsStream(source)
            ?: javaClass.classLoader.getResourceAsStream(source))?.use { it.readBytes() }
            ?: error("resource not found: $source")
        newFile(file).writeBytes(bytes)
        return file
    }

    override fun getJarFile(): File {
        return Plugin.getInstance(context)?.nativeJarFile() ?: context.jarFile ?: AfyBrokerRuntime.nativePlugin(context).file
    }

    override fun getDataFolder(): File {
        return Plugin.getInstance(context)?.nativeDataFolder() ?: context.dataFolder ?: AfyBrokerRuntime.nativePlugin(context).dataFolder
    }

    override fun getPlatformData(): Map<String, Any> {
        return emptyMap()
    }
}

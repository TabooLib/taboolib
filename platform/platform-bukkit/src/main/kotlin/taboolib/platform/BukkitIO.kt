package taboolib.platform

import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import taboolib.common.TabooLib
import taboolib.common.io.newFile
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.PluginContext
import java.io.File

/**
 * TabooLib
 * taboolib.platform.BukkitIO
 *
 * @author sky
 * @since 2021/6/14 11:10 下午
 */
class BukkitIO(private val context: PluginContext) : PlatformIO {

    constructor() : this(TabooLib.activeContext())

    val nativePlugin: Plugin
        get() = BukkitPlatform.getNativePlugin(context)

    val plugin: Plugin
        get() = BukkitPlatform.getNativePlugin(context)

    override val pluginId: String
        get() {
            if (context.pluginId.isNotBlank()) {
                return context.pluginId
            }
            val native = context.nativePlugin as? Plugin
            return native?.description?.name ?: context.pluginId
        }

    override val pluginVersion: String
        get() {
            if (context.isChild && context.pluginVersion.isNotBlank()) {
                return context.pluginVersion
            }
            val native = context.nativePlugin as? Plugin
            return native?.description?.version ?: context.pluginVersion
        }

    override val isPrimaryThread: Boolean
        get() = Bukkit.isPrimaryThread()

    @Suppress("UNCHECKED_CAST")
    override fun <T> server(): T {
        return Bukkit.getServer() as T
    }

    private fun formatMessage(msg: Any): String {
        return if (context.isChild) "[${context.pluginId}] $msg" else msg.toString()
    }

    override fun info(vararg message: Any?) {
        val logger = BukkitPlatform.getNativePlugin(context).logger
        message.filterNotNull().forEach { logger.info(formatMessage(it)) }
    }

    override fun severe(vararg message: Any?) {
        val logger = BukkitPlatform.getNativePlugin(context).logger
        message.filterNotNull().forEach { logger.severe(formatMessage(it)) }
    }

    override fun warning(vararg message: Any?) {
        val logger = BukkitPlatform.getNativePlugin(context).logger
        message.filterNotNull().forEach { logger.warning(formatMessage(it)) }
    }

    override fun releaseResourceFile(source: String, target: String, replace: Boolean): File {
        val file = File(getDataFolder(), target)
        if (file.exists() && !replace) {
            return file
        }
        // 共享核模式下 BukkitIO 位于 L2 类加载器，必须优先从目标插件的 ClassLoader / Plugin 读取资源
        val stream = context.pluginClassLoader?.getResourceAsStream(source)
            ?: (context.nativePlugin as? Plugin)?.getResource(source)
            ?: javaClass.classLoader.getResourceAsStream(source)
            ?: error("resource not found: $source (plugin=${context.pluginId})")
        stream.use { input ->
            newFile(file).writeBytes(input.readBytes())
        }
        return file
    }

    override fun getJarFile(): File {
        taboolib.common.platform.Plugin.getInstance(context)?.nativeJarFile()?.let { return it }
        context.jarFile?.let { return it }
        val native = nativePlugin
        return File(native.javaClass.protectionDomain.codeSource.location.toURI())
    }

    override fun getDataFolder(): File {
        taboolib.common.platform.Plugin.getInstance(context)?.nativeDataFolder()?.let { return it }
        context.dataFolder?.let { return it }
        return nativePlugin.dataFolder
    }

    override fun getPlatformData(): Map<String, Any> {
        return mapOf(
            "bukkitVersion" to Bukkit.getVersion(),
            "bukkitName" to Bukkit.getName(),
            "onlineMode" to if (Bukkit.getOnlineMode()) 1 else 0
        )
    }
}

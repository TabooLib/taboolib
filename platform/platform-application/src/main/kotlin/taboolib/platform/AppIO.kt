package taboolib.platform

import taboolib.common.TabooLib
import taboolib.common.io.newFile
import taboolib.common.platform.Plugin
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.io.File
import java.net.JarURLConnection
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * TabooLib
 * taboolib.platform.AppIO
 *
 * @author sky
 * @since 2021/6/14 11:10 下午
 */
class AppIO(private val context: PluginContext) : PlatformIO {

    constructor() : this(TabooLib.activeContext())

    val date: String
        get() = LocalTime.now().format(TIME_FORMATTER)

    override val pluginId: String
        get() = context.pluginId.ifEmpty { "application" }

    override val pluginVersion: String
        get() = context.pluginVersion.ifEmpty { "application" }

    override val isPrimaryThread: Boolean
        get() = true

    override fun <T> server(): T {
        error("Unsupported")
    }

    override fun info(vararg message: Any?) {
        message.filterNotNull().forEach {
            println("[$date][INFO] $it")
        }
    }

    override fun severe(vararg message: Any?) {
        message.filterNotNull().forEach {
            println("[$date][ERROR] $it")
        }
    }

    override fun warning(vararg message: Any?) {
        message.filterNotNull().forEach {
            println("[$date][WARN] $it")
        }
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
        Plugin.getInstance(context)?.nativeJarFile()?.let { return it }
        context.jarFile?.let { return it }
        return resolveCodeSourceJar()
    }

    override fun getDataFolder(): File {
        Plugin.getInstance(context)?.nativeDataFolder()?.let { return it }
        context.dataFolder?.let { return it }
        context.get(NATIVE_DATA_FOLDER_KEY)?.let { return it }
        return File(getJarFile().parent ?: ".")
    }

    override fun getPlatformData(): Map<String, Any> {
        return emptyMap()
    }

    private fun resolveCodeSourceJar(): File {
        val location = runCatching { AppIO::class.java.protectionDomain?.codeSource?.location }.getOrNull()
            ?: return File(".")
        return runCatching {
            if ("jar" == location.protocol) {
                File((location.openConnection() as JarURLConnection).jarFileURL.toURI())
            } else {
                File(location.toURI())
            }
        }.getOrElse { File(".") }
    }

    companion object {

        private val TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss")
        private val NATIVE_DATA_FOLDER_KEY = ContextKey.of<File>("AppIO.nativeDataFolder")

        @Deprecated("Use PluginContext.dataFolder instead")
        var nativeDataFolder: File?
            get() = TabooLib.activeContextOrNull()?.get(NATIVE_DATA_FOLDER_KEY)
            set(value) {
                val ctx = TabooLib.activeContextOrNull() ?: return
                if (value == null) {
                    ctx.remove(NATIVE_DATA_FOLDER_KEY)
                } else {
                    ctx.put(NATIVE_DATA_FOLDER_KEY, value)
                }
            }
    }
}
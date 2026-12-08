package taboolib.common.light

import taboolib.common.LifeCycle
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.platform.PlatformPluginDescriptor
import taboolib.common.runtime.platform.PlatformProvider
import taboolib.common.runtime.platform.PlatformSession
import java.io.File
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/** TabooLib 共享模式清单在 JAR 中的路径。 */
internal const val MANIFEST_ENTRY = "META-INF/taboolib/manifest.properties"

/** 写出一个只含文本条目的 JAR（总会附带一个占位条目，保证是合法 ZIP）。 */
internal fun writeJar(file: File, entries: Map<String, String> = emptyMap()): File {
    file.parentFile.mkdirs()
    JarOutputStream(file.outputStream()).use { out ->
        (entries + ("marker.txt" to file.name)).forEach { (name, content) ->
            out.putNextEntry(JarEntry(name))
            out.write(content.toByteArray(Charsets.UTF_8))
            out.closeEntry()
        }
    }
    return file
}

/** 写出一个带 [FakePlatform] 平台描述文件的轻插件 JAR。 */
internal fun pluginJar(
    dir: File,
    id: String,
    version: String = "1.0.0",
    depend: List<String> = emptyList(),
    softDepend: List<String> = emptyList(),
    fileName: String = "$id.jar",
): File = writeJar(
    File(dir, fileName),
    mapOf(
        FakePlatform.DESCRIPTOR_ENTRY to """
            name=$id
            version=$version
            main=com.test.${id.replace('-', '_')}.boot.Main
            depend=${depend.joinToString(",")}
            softdepend=${softDepend.joinToString(",")}
        """.trimIndent()
    ),
)

/** 创建绑定 [platform] 的宿主上下文，默认已处于 `ACTIVE`。 */
internal fun newHost(platform: FakePlatform, dataFolder: File, stage: LifeCycle = LifeCycle.ACTIVE): PluginContext =
    PluginContext("Host-${UUID.randomUUID()}", "1.0.0", dataFolder, null, FakePlatform::class.java.classLoader, Any()).apply {
        put(PlatformProvider.CONTEXT_KEY, platform)
        currentLifeCycle = stage
    }

/**
 * 记录生命周期事件的假平台：描述文件为 JAR 内的 `plugin.properties`，事件格式为 `<STAGE>:<id>`。
 */
internal class FakePlatform : PlatformProvider {

    val events: MutableList<String> = CopyOnWriteArrayList()

    /** 视为已安装的平台原生插件。 */
    val nativePlugins = mutableSetOf<String>()

    /** 已安装原生插件对应的隔离类加载器（用于验证跨原生插件委托查表）。 */
    val nativePluginClassLoaders = mutableMapOf<String, ClassLoader>()

    /** 推进到 `ENABLE` 时抛异常的轻插件 ID。 */
    val failOnEnable = mutableSetOf<String>()

    /** 推进到 `ENABLE` 后将上下文标记为中止的轻插件 ID。 */
    val abortOnEnable = mutableSetOf<String>()

    /** 只保留 `ENABLE` / `DISABLE` 事件，便于断言加载与卸载顺序。 */
    fun toggles(): List<String> = events.filter { it.startsWith("ENABLE:") || it.startsWith("DISABLE:") }

    override fun platformId(): String = "fake"

    override fun open(context: PluginContext): PlatformSession = Session(context)

    override fun isNativePluginPresent(pluginName: String): Boolean = nativePlugins.any { it.equals(pluginName, ignoreCase = true) }

    override fun resolveNativePluginClassLoader(pluginName: String): ClassLoader? =
        nativePluginClassLoaders.entries.firstOrNull { it.key.equals(pluginName, ignoreCase = true) }?.value

    override fun readPluginDescriptor(jarFile: File): PlatformPluginDescriptor? = JarFile(jarFile).use { jar ->
        val entry = jar.getJarEntry(DESCRIPTOR_ENTRY) ?: return null
        val props = jar.getInputStream(entry).use { input -> Properties().apply { load(input) } }
        fun list(key: String) = props.getProperty(key).orEmpty().split(',').filter { it.isNotBlank() }
        PlatformPluginDescriptor(
            props.getProperty("name"),
            props.getProperty("version"),
            props.getProperty("main"),
            list("depend"),
            list("softdepend"),
            props.getProperty("description"),
        )
    }

    private inner class Session(private val ctx: PluginContext) : PlatformSession {

        override fun getContext(): PluginContext = ctx

        override fun lifeCycle(stage: LifeCycle) {
            val id = ctx.pluginId
            if (stage == LifeCycle.ENABLE && id in failOnEnable) {
                throw IllegalStateException("boom:$id")
            }
            ctx.currentLifeCycle = stage
            events += "$stage:$id"
            if (stage == LifeCycle.ENABLE && id in abortOnEnable) {
                ctx.isStopped = true
            }
            if (stage == LifeCycle.DISABLE) {
                close()
            }
        }

        override fun scheduleActive() {
            events += "SCHEDULE:${ctx.pluginId}"
        }

        override fun close() {
            ctx.close()
        }
    }

    companion object {
        const val DESCRIPTOR_ENTRY = "plugin.properties"
    }
}

package taboolib.common.light

import taboolib.common.runtime.platform.PlatformProvider
import java.io.File
import java.util.Properties
import java.util.jar.JarFile

/**
 * 轻插件声明描述符——不引入私有配置文件，也不在 `common` 中解析各平台 YAML/JSON 格式：
 * <ol>
 *   <li>读取 `META-INF/taboolib/manifest.properties`（TabooLib 6.5/7.0 共享模式清单：`plugin-id`、`plugin-package`、`modules`）；</li>
 *   <li>委托当前平台 [PlatformProvider.readPluginDescriptor] 用各自原生解析器提取插件名、版本、主类与依赖列表；</li>
 *   <li>零配置兜底：裸 JAR 直接以文件名（去 `.jar`）作 [id]，版本默认 `"1.0.0"`。</li>
 * </ol>
 */
data class LightPluginDescriptor(
    /** 轻插件唯一逻辑 ID（仅允许 `[a-zA-Z0-9._-]`）。 */
    val id: String,
    /** 轻插件版本号。 */
    val version: String = DEFAULT_VERSION,
    /** 轻插件根包名，用于 TabooLib 类扫描；无法推断时为 `null`。 */
    val mainPackage: String? = null,
    /** 硬依赖：缺失时拒绝加载，且存在下游时拒绝卸载。 */
    val depends: List<String> = emptyList(),
    /** 软依赖：存在时先于本插件加载并对其类可见，缺失不影响加载。 */
    val softDepends: List<String> = emptyList(),
    /** manifest 中声明的 TabooLib 模块，加载前需确保已挂载到共享核。 */
    val requiredModules: Set<String> = emptySet(),
    /** 轻插件简短描述。 */
    val description: String = "",
) {

    internal var runtimeSeries: String? = null
        private set

    companion object {

        private const val DEFAULT_VERSION = "1.0.0"
        private const val MANIFEST_PATH = "META-INF/taboolib/manifest.properties"
        private val VALID_ID = Regex("[a-zA-Z0-9._-]+")

        /**
         * 从 JAR 中解析轻插件描述符。字段优先级：平台描述文件 > TabooLib manifest > 文件名兜底。
         *
         * @param jarFile 轻插件 JAR
         * @param provider 当前平台实现，为 `null` 时跳过平台描述文件
         * @throws IllegalArgumentException JAR 不存在、ID 非法或插件不是 TabooLib 共享模式时抛出
         */
        @JvmStatic
        @JvmOverloads
        fun read(jarFile: File, provider: PlatformProvider? = null): LightPluginDescriptor {
            require(jarFile.isFile) { "LightPlugin JAR does not exist: ${jarFile.absolutePath}" }
            val manifest = readManifest(jarFile)
            val mode = manifest?.getProperty("runtime-mode").trimToNull()?.lowercase()
            require(mode == null || mode == "shared") {
                "Plugin '${jarFile.name}' uses runtime-mode=$mode; only TabooLib shared-mode plugins can run as LightPlugin."
            }

            val platform = provider?.readPluginDescriptor(jarFile)
            val id = platform?.name.trimToNull() ?: manifest?.getProperty("plugin-id").trimToNull() ?: jarFile.nameWithoutExtension.trim()
            require(VALID_ID.matches(id) && id != "." && id != "..") {
                "Invalid light plugin id '$id' in ${jarFile.name} (allowed: [a-zA-Z0-9._-])"
            }
            val depends = (platform?.depends ?: manifest?.getProperty("plugin-depends")?.split(',')).toDependencyIds(id)

            return LightPluginDescriptor(
                id = id,
                version = platform?.version.trimToNull() ?: manifest?.getProperty("plugin-version").trimToNull() ?: DEFAULT_VERSION,
                mainPackage = manifest?.getProperty("plugin-package").trimToNull()?.removeSuffix(".")?.ifEmpty { null } ?: packageOf(platform?.mainClass),
                depends = depends,
                // 同时出现在硬依赖中的软依赖以硬依赖为准
                softDepends = (platform?.softDepends ?: manifest?.getProperty("plugin-soft-depends")?.split(',')).toDependencyIds(id, *depends.toTypedArray()),
                requiredModules = manifest?.getProperty("modules").orEmpty().split(',').map { it.trim() }.filterTo(LinkedHashSet()) { it.isNotEmpty() },
                description = platform?.description ?: manifest?.getProperty("plugin-description").orEmpty(),
            ).also { it.runtimeSeries = manifest?.getProperty("series").trimToNull() }
        }

        /** 读取 TabooLib 共享模式清单，JAR 中不存在时返回 `null`。 */
        private fun readManifest(jarFile: File): Properties? {
            return JarFile(jarFile).use { jar ->
                val entry = jar.getJarEntry(MANIFEST_PATH) ?: return null
                jar.getInputStream(entry).reader(Charsets.UTF_8).use { reader -> Properties().apply { load(reader) } }
            }
        }

        /** 由平台主类推断插件根包：TabooLib 的平台入口类位于 `<根包>.boot` 下，此时取其上一级。 */
        private fun packageOf(mainClass: String?): String? {
            val pkg = mainClass.trimToNull()?.substringBeforeLast('.', "") ?: return null
            return pkg.removeSuffix(".boot").ifEmpty { null }
        }

        /** 规范化依赖列表：去空白、去重，并排除自身及 [excluded] 中的 ID（大小写不敏感）。 */
        private fun List<String>?.toDependencyIds(vararg excluded: String): List<String> {
            return orEmpty().map { it.trim() }.filter { dep -> dep.isNotEmpty() && excluded.none { it.equals(dep, ignoreCase = true) } }.distinct()
        }

        private fun String?.trimToNull(): String? {
            return this?.trim()?.ifEmpty { null }
        }
    }
}

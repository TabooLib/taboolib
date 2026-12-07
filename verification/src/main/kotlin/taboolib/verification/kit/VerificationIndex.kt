package taboolib.verification.kit

import java.io.File
import java.io.FileInputStream
import java.net.URL
import java.util.Properties
import java.util.regex.Pattern

/**
 * 统一读取 `verification-index.properties`，供 L1/L2/L3 全部测试套件共享。
 */
class VerificationIndex private constructor(
    val version: String,
    val rootDir: File,
    val moduleJars: Map<String, File>,
    val depFixtures: Map<String, File>,
    val serverApiUrls: List<URL>,
) {

    fun requireModuleJar(artifactId: String): File {
        return moduleJars[artifactId] ?: error("Missing staged shadowJar for module '$artifactId'")
    }

    fun probeOutputDirs(name: String): List<File> {
        val raw = System.getProperty("taboolib.probe.output.$name")
            ?: error("Missing system property 'taboolib.probe.output.$name' (run via :verification:liveTest)")
        return raw.split(File.pathSeparator)
            .map { File(it.trim()) }
            .filter { it.exists() }
    }

    companion object {

        @Volatile
        private var cached: VerificationIndex? = null

        fun load(): VerificationIndex {
            cached?.let { return it }
            val path = System.getProperty("taboolib.verification.index")
                ?: error("Missing system property 'taboolib.verification.index'")
            val file = File(path)
            require(file.isFile) { "Verification index file not found: ${file.absolutePath}" }
            val props = Properties()
            FileInputStream(file).use { props.load(it) }

            val version = requireNotNull(props.getProperty("taboolib.version")) { "Missing taboolib.version" }
            val rootDir = File(requireNotNull(props.getProperty("taboolib.rootDir")) { "Missing taboolib.rootDir" })

            val modules = sortedMapOf<String, File>()
            for (key in props.stringPropertyNames()) {
                if (key.startsWith("module.")) {
                    val mod = key.removePrefix("module.")
                    val jar = File(props.getProperty(key))
                    require(jar.isFile) { "Staged shadowJar missing for module '$mod': ${jar.absolutePath}" }
                    modules[mod] = jar
                }
            }
            require(modules.isNotEmpty()) { "No module shadowJars found in verification index" }

            val deps = LinkedHashMap<String, File>()
            for (line in props.getProperty("fixtures.deps", "").split(Regex("\r?\n"))) {
                val eq = line.indexOf('=')
                if (eq > 0) {
                    val f = File(line.substring(eq + 1).trim())
                    require(f.isFile) { "Missing dep fixture: ${f.absolutePath}" }
                    deps[line.substring(0, eq).trim()] = f
                }
            }

            val apiUrls = ArrayList<URL>()
            val rawApi = props.getProperty("fixtures.serverApi", "")
            if (rawApi.isNotEmpty()) {
                for (entry in rawApi.split(Pattern.quote(File.pathSeparator).toRegex())) {
                    val f = File(entry)
                    if (f.isFile) apiUrls += f.toURI().toURL()
                }
            }

            return VerificationIndex(
                version = version,
                rootDir = rootDir,
                moduleJars = modules.toMap(),
                depFixtures = deps.toMap(),
                serverApiUrls = apiUrls.toList(),
            ).also { cached = it }
        }
    }
}

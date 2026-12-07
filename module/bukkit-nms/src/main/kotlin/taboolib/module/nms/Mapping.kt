package taboolib.module.nms

import com.google.gson.JsonParser
import taboolib.common.TabooLib
import taboolib.common.env.RuntimeEnv
import taboolib.common.io.newFile
import taboolib.common.io.runningResources
import taboolib.common.platform.function.warning
import taboolib.common.util.t
import taboolib.common.util.unsafeLazy
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * TabooLib
 * taboolib.module.nms.Mapping
 *
 * @author sky
 * @since 2021/6/17 10:59 下午
 */
class Mapping(
    // <Spigot.SimpleName, Spigot.FullName>
    val classMapSpigotS2F: MutableMap<String, String> = HashMap(),
    // 内存换性能
    // <Spigot.FullName, Mojang.FullName>
    val classMapSpigotToMojang: MutableMap<String, String> = HashMap(),
    // <Mojang.SimpleName, Mojang.Fullname>
    val classMapMojangS2F: MutableMap<String, String> = HashMap(),
    // <Mojang.FullName, Spigot.FullName>
    val classMapMojangToSpigot: MutableMap<String, String> = HashMap(),
    // 字段
    val fields: MutableList<Field> = ArrayList(),
    // 函数 1.18+
    val methods: MutableList<Method> = ArrayList(),
) {

    private val fieldIndex = PathIndex(fields) { it.path }

    private val methodIndex = PathIndex(methods) { it.path }

    @PublishedApi
    internal fun fieldsForClass(path: String): List<Field> = fieldIndex.get(path)

    @PublishedApi
    internal fun methodsForClass(path: String): List<Method> = methodIndex.get(path)

    private class PathIndex<T>(
        private val source: List<T>,
        private val pathOf: (T) -> String,
    ) {
        @Volatile
        private var snapshot: Pair<Int, Map<String, List<T>>>? = null

        fun get(path: String): List<T> {
            val size = source.size
            var snap = snapshot
            if (snap == null || snap.first != size) {
                synchronized(this) {
                    val currentSize = source.size
                    snap = snapshot
                    if (snap == null || snap!!.first != currentSize) {
                        val map = HashMap<String, MutableList<T>>()
                        for (item in source) {
                            map.getOrPut(pathOf(item)) { ArrayList(4) }.add(item)
                        }
                        snap = currentSize to map
                        snapshot = snap
                    }
                }
            }
            return snap!!.second[path] ?: emptyList()
        }
    }

    /**
     * O(1) 按类名索引查询字段的 Mojang 混淆名。
     */
    fun findFieldMojang(path: String, name: String, matchMojangToo: Boolean = false): String? {
        for (f in fieldsForClass(path)) {
            if (f.translateName == name || (matchMojangToo && f.mojangName == name)) {
                return f.mojangName
            }
        }
        return null
    }

    /**
     * O(1) 按类名索引查询字段的转译名（Deobf）。
     */
    fun findFieldTranslate(path: String, mojangName: String): String? {
        for (f in fieldsForClass(path)) {
            if (f.mojangName == mojangName) {
                return f.translateName
            }
        }
        return null
    }

    /**
     * O(1) 按类名索引查询方法（通过 translateName 或可选 mojangName 匹配）。
     */
    inline fun findMethodByName(
        path: String,
        name: String,
        matchMojangToo: Boolean = false,
        descriptorPredicate: (String) -> Boolean,
    ): Method? {
        for (m in methodsForClass(path)) {
            if ((m.translateName == name || (matchMojangToo && m.mojangName == name)) && descriptorPredicate(m.descriptor)) {
                return m
            }
        }
        return null
    }

    /**
     * O(1) 按类名索引查询方法（通过 mojangName 匹配）。
     */
    inline fun findMethodByMojang(
        path: String,
        mojangName: String,
        descriptorPredicate: (String) -> Boolean,
    ): Method? {
        for (m in methodsForClass(path)) {
            if (m.mojangName == mojangName && descriptorPredicate(m.descriptor)) {
                return m
            }
        }
        return null
    }

    /**
     * 根据 Spigot 全限定类名重建唯一的短类名索引
     * 不同包下存在同名类时不写入索引，避免历史 NMS 路径被错误映射。
     */
    internal fun rebuildSpigotSimpleNames() {
        val ambiguousSpigotNames = HashSet<String>()
        classMapSpigotS2F.clear()
        for (spigotName in classMapSpigotToMojang.keys) {
            if (!spigotName.startsWith("net.minecraft.")) continue
            val simpleName = spigotName.substringAfterLast('.', "")
            val previousName = classMapSpigotS2F[simpleName]
            if (previousName != null && previousName != spigotName) {
                // simple-name 仅用于唯一类回退，冲突项必须保留原路径匹配。
                classMapSpigotS2F.remove(simpleName)
                ambiguousSpigotNames += simpleName
            } else if (simpleName !in ambiguousSpigotNames) {
                classMapSpigotS2F[simpleName] = spigotName
            }
        }
    }

    /**
     * 字段映射
     */
    data class Field(val path: String, val mojangName: String, val translateName: String) {

        val className = path.substringAfterLast('.', "")
    }

    /**
     * 方法映射，1.18+
     */
    data class Method(val path: String, val mojangName: String, val translateName: String, val descriptor: String) {

        val className = path.substringAfterLast('.', "")
    }

    // region spigot/paper/exchange 读取逻辑
    companion object {

        const val OSS_URL = "https://skymc.oss-cn-shanghai.aliyuncs.com/taboolib/resources/"

        val mappingJson: ByteArray? by unsafeLazy {
            var mappingJson = Mapping::class.java.classLoader?.getResourceAsStream("mapping.json")?.use { it.readBytes() }
                ?: runCatching { runningResources["mapping.json"] }.getOrNull()
            if (mappingJson == null) {
                // 从文件系统中获取
                val localCache = File("cache/mapping.json")
                if (localCache.exists()) {
                    mappingJson = localCache.readBytes()
                } else {
                    warning(
                        """
                        未能找到资源文件 "mapping.json"，请重启服务器并检查插件是否正常工作。
                        Resource file "mapping.json" not found, please restart the server and check if the plugin is working properly.
                    """.t()
                    )
                    val available = runCatching { runningResources.keys }.getOrDefault(emptySet())
                    warning(
                        """
                        已检索到的资源文件: $available
                        Available resource files: $available
                    """.t()
                    )
                    return@unsafeLazy null
                }
            }
            // 仅在缺失或内容变化时写入缓存文件
            val cacheFile = File("cache/mapping.json")
            if (!cacheFile.exists() || cacheFile.length() != mappingJson.size.toLong() || !cacheFile.readBytes().contentEquals(mappingJson)) {
                newFile(cacheFile).writeBytes(mappingJson)
            }
            mappingJson
        }

        /**
         * 读取 Spigot 格式的映射文件
         */
        fun spigot(inputStreamCombined: InputStream, inputStreamFields: InputStream): Mapping {
            // region
            val time = System.currentTimeMillis()
            val mapping = Mapping()
            // 解析类名映射
            inputStreamCombined.use {
                it.bufferedReader().forEachLine { line ->
                    if (line.startsWith('#')) {
                        return@forEachLine
                    }
                    if (line.contains(' ')) {
                        val name = line.substringAfterLast(' ')
                        mapping.classMapSpigotS2F[name.substringAfterLast('/', "")] = name.replace('/', '.')
                    }
                }
            }
            // 解析字段映射
            inputStreamFields.use {
                it.bufferedReader().forEachLine { line ->
                    if (line.startsWith('#')) {
                        return@forEachLine
                    }
                    val args = line.split(' ')
                    if (args.size >= 3) {
                        // 1.18 开始支持方法映射
                        if (args[2].startsWith('(')) {
                            val name = args.last()
                            val parameter = args[args.size - 2]
                            mapping.methods += Method(args[0].replace('/', '.'), args[1], name, parameter)
                        } else {
                            mapping.fields += Field(args[0].replace('/', '.'), args[1], args[2])
                        }
                    }
                }
            }
            TabooLib.debug("Spigot 映射表已加载，用时 {0} 毫秒。", System.currentTimeMillis() - time)
            TabooLib.debug("Classes: ${mapping.classMapSpigotS2F.size}, Fields: ${mapping.fields.size}, Methods: ${mapping.methods.size}")
            return mapping
            // endregion
        }

        /**
         * 读取 Paper 格式 (reobf.tiny) 的映射文件
         *
         * @param targetVersion 指定加载哪个版本的映射，为 null 时自动检测当前运行版本。
         *                      在 26.1+ 非混淆服务端中，需要指定最后一个混淆版本（如 1.21.11）来获取 Spigot → Mojang 类名映射。
         */
        fun paper(targetVersion: String? = null): Mapping {
            // region
            val time = System.currentTimeMillis()
            val mapping = Mapping()
            var inputStream = if (targetVersion == null) obcClass("CraftServer").classLoader.getResourceAsStream("META-INF/mappings/reobf.tiny") else null
            // 如果 inputStream 为空，说明是 Spigot 服务端或需要加载指定版本的映射
            if (inputStream == null) {
                var reobfFile = ""
                var reobfHash = ""
                // 读取 mapping.json，远程下载对应版本的 reobf.tiny
                val version = targetVersion ?: if (MinecraftVersion.isUniversal) MinecraftVersion.runningVersion else "1.17"
                JsonParser().parse(mappingJson!!.decodeToString()).asJsonArray.forEach {
                    val obj = it.asJsonObject
                    if (version == obj["version"].asString) {
                        val reobf = obj["reobf"].asJsonObject
                        reobfFile = reobf["file"].asString
                        reobfHash = reobf["hash"].asString
                        RuntimeEnv.ENV_ASSETS.loadAssets(reobfHash.substring(0, 2) + File.separator + reobfFile, reobfHash, "${OSS_URL}$reobfFile", false)
                    }
                }
                inputStream = FileInputStream("assets/${reobfHash.substring(0, 2)}/$reobfFile")
            }
            inputStream.use {
                var i = 0
                var mojangName = ""
                it.bufferedReader().forEachLine { line ->
                    // 第一行忽略
                    if (i++ == 0) return@forEachLine
                    // 成员
                    val args = line.split('	')
                    // 类
                    // Paper 在运行时会将类转换为 Mojang Deobf 名
                    if (args[0] == "c") {
                        mojangName = args[1].replace('/', '.')
                        val spigotName = args[2].replace('/', '.')
                        mapping.classMapSpigotToMojang[spigotName] = mojangName
                        mapping.classMapMojangToSpigot[mojangName] = spigotName
                        mapping.classMapMojangS2F[mojangName.substringAfterLast('.', "")] = mojangName
                    }
                    // 方法
                    // Paper 在运行时会将方法转换为 Mojang Deobf 名，但 Spigot 不会（Spigot 环境时，方法名为 Mojang Obf 名）
                    else if (args[1] == "m" && !args[3].startsWith("lambda\$")) {
                        mapping.methods += Method(
                            mojangName,
                            args[4], // Mojang obf
                            args[3], // Mojang DeObf
                            args[2]  // descriptor
                        )
                    }
                    // 字段
                    // Paper 在运行时会将字段转换为 Mojang Deobf 名，但 Spigot 不会（Spigot 环境时，字段名为 Mojang Obf 名）
                    else if (args[1] == "f") {
                        mapping.fields += Field(
                            mojangName,
                            args[4], // Mojang obf
                            args[3]  // Mojang DeObf
                        )
                    }
                }
            }
            mapping.rebuildSpigotSimpleNames()
            TabooLib.debug("Paper 映射表已加载，用时 {0} 毫秒。", System.currentTimeMillis() - time)
            TabooLib.debug("Classes: {0}, Fields: {1}, Methods: {2}", mapping.classMapSpigotToMojang.size, mapping.fields.size, mapping.methods.size)
            return mapping
            // endregion
        }
    }
    // endregion
}

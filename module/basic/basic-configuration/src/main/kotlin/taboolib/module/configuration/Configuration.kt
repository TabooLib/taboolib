package taboolib.module.configuration

import com.electronwill.nightconfig.core.conversion.ObjectConverter
import org.tabooproject.reflex.Reflex.Companion.invokeConstructor
import org.tabooproject.reflex.Reflex.Companion.invokeMethod
import org.tabooproject.reflex.Reflex.Companion.unsafeInstance
import taboolib.library.configuration.ConfigurationSection
import java.io.File
import java.io.InputStream
import java.io.Reader
import java.util.stream.IntStream

/**
 * TabooLib
 * taboolib.module.configuration.Configuration
 *
 * @author mac
 * @since 2021/11/22 12:30 上午
 */
interface Configuration : ConfigurationSection {

    /**
     * 文件
     */
    var file: File?

    /**
     * 重载代数，用于缓存失效（例如 `ReloadAwareLazy`）。
     *
     * 默认使用“文件指纹”或“内容哈希”来提供一个会随配置变化而变化的值：
     * - 若存在关联文件，则使用 `lastModified XOR length`
     * - 否则使用 `saveToString().hashCode()`
     *
     * 如需更高性能或更精确的控制，可在实现中覆盖为实例级别的计数器/版本号。
     */
    val reloadGeneration: Int
        get() {
            val file = file
            if (file != null && file.exists()) {
                return (file.lastModified() xor file.length()).hashCode()
            }
            return saveToString().hashCode()
        }

    /**
     * 保存为字符串
     */
    fun saveToString(): String

    /**
     * 保存到文件
     *
     * @param file 文件
     */
    fun saveToFile(file: File? = null)

    /**
     * 从文件加载
     *
     * @param file 文件
     */
    fun loadFromFile(file: File)

    /**
     * 从字符串加载
     *
     * @param contents 字符串
     */
    fun loadFromString(contents: String)

    /**
     * 从 [Reader] 加载
     *
     * @param reader 输入流
     */
    fun loadFromReader(reader: Reader)

    /**
     * 从 [InputStream] 加载
     *
     * @param inputStream 输入流
     */
    fun loadFromInputStream(inputStream: InputStream)

    /**
     * 重载
     */
    fun reload()

    /**
     * 注册重载回调
     *
     * @param runnable 回调
     */
    fun onReload(runnable: Runnable)

    /**
     * 变更类型
     *
     * @param type 类型
     */
    fun changeType(type: Type)

    companion object {

        /**
         * 识别可能的 [ConfigurationSection] 类型
         */
        fun parse(any: Any, type: Type = Type.YAML, concurrent: Boolean = true): ConfigurationSection {
            val unwrapped = ConfigSection.unwrap(any)
            if (unwrapped is Map<*, *>) {
                return fromMap(unwrapped, type, concurrent)
            }
            return empty(type, concurrent)
        }

        /**
         * 创建空配置
         *
         * @param type 类型
         * @param concurrent 是否支持并发
         * @return [Configuration]
         */
        fun empty(type: Type = Type.YAML, concurrent: Boolean = true): Configuration {
            val format = type.newFormat()
            return ConfigFile(if (concurrent) format.createConcurrentConfig() else format.createConfig { LinkedHashMap() })
        }

        /**
         * 从文件加载
         *
         * @param file 文件
         * @param type 类型
         * @param concurrent 是否支持并发
         * @return [Configuration]
         */
        fun loadFromFile(file: File, type: Type? = null, concurrent: Boolean = true): Configuration {
            val format = (type ?: getTypeFromFile(file)).newFormat()
            val configFile = ConfigFile(if (concurrent) format.createConcurrentConfig() else format.createConfig { LinkedHashMap() })
            configFile.loadFromFile(file)
            return configFile
        }

        /**
         * 批量从文件加载配置，支持多线程并发读盘解析，并严格按传入顺序返回结果。
         *
         * @param files 待加载的有序文件集合
         * @param type 配置类型；为 null 时按各文件扩展名自动推断
         * @param concurrent 是否支持并发
         * @param parallel 是否启用多线程并发解析（单文件时自动串行）
         * @param onLoaded 单文件解析完成后在解析线程执行的纯后处理（如 `expandVariants()`），不得修改非线程安全全局状态
         * @param onError 单文件解析失败回调（在调用线程按原顺序触发）；为 null 时在调用线程按原顺序重抛首个异常
         * @return 按传入顺序排列的文件与配置映射
         */
        fun loadFromFiles(
            files: Collection<File>,
            type: Type? = null,
            concurrent: Boolean = true,
            parallel: Boolean = true,
            onLoaded: (File, Configuration) -> Unit = { _, _ -> },
            onError: ((File, Throwable) -> Unit)? = null,
        ): Map<File, Configuration> {
            if (files.isEmpty()) {
                return emptyMap()
            }
            val ordered = if (files is List<File>) files else files.toList()
            val configs = arrayOfNulls<Configuration>(ordered.size)
            val errors = arrayOfNulls<Throwable>(ordered.size)
            val parseIndex: (Int) -> Unit = { index ->
                val file = ordered[index]
                try {
                    val conf = loadFromFile(file, type, concurrent)
                    onLoaded(file, conf)
                    configs[index] = conf
                } catch (ex: Throwable) {
                    errors[index] = ex
                }
            }
            if (parallel && ordered.size > 1) {
                IntStream.range(0, ordered.size).parallel().forEach(parseIndex)
            } else {
                for (index in ordered.indices) {
                    parseIndex(index)
                }
            }
            val result = LinkedHashMap<File, Configuration>(ordered.size)
            for (index in ordered.indices) {
                val file = ordered[index]
                val error = errors[index]
                if (error != null) {
                    if (onError != null) {
                        onError(file, error)
                        continue
                    }
                    throw error
                }
                val conf = configs[index]
                if (conf != null) {
                    result[file] = conf
                }
            }
            return result
        }

        /**
         * 按目录前序递归扫描并批量加载配置文件，支持目录剪枝、文件过滤与多线程并发解析。
         * 返回的映射严格保持与递归 `listFiles()` 一致的遍历顺序，便于主线程按确定顺序注册。
         *
         * @param folder 根目录或单个文件
         * @param filter 文件过滤条件，默认匹配 `.yml` 与 `.yaml`
         * @param directoryFilter 目录进入条件，返回 false 时跳过整棵子目录
         * @param type 配置类型；为 null 时按各文件扩展名自动推断
         * @param concurrent 是否支持并发
         * @param parallel 是否启用多线程并发解析
         * @param onLoaded 单文件解析完成后在解析线程执行的纯后处理
         * @param onError 单文件解析失败回调（在调用线程按原顺序触发）；为 null 时在调用线程按原顺序重抛首个异常
         * @return 按目录前序顺序排列的文件与配置映射
         */
        fun loadFromFolder(
            folder: File,
            filter: (File) -> Boolean = { it.isFile && (it.extension == "yml" || it.extension == "yaml") },
            directoryFilter: (File) -> Boolean = { true },
            type: Type? = null,
            concurrent: Boolean = true,
            parallel: Boolean = true,
            onLoaded: (File, Configuration) -> Unit = { _, _ -> },
            onError: ((File, Throwable) -> Unit)? = null,
        ): Map<File, Configuration> {
            val collected = ArrayList<File>()
            fun collect(current: File) {
                if (current.isDirectory) {
                    if (!directoryFilter(current)) {
                        return
                    }
                    current.listFiles()?.forEach { collect(it) }
                } else if (filter(current)) {
                    collected += current
                }
            }
            collect(folder)
            return loadFromFiles(
                files = collected,
                type = type,
                concurrent = concurrent,
                parallel = parallel,
                onLoaded = onLoaded,
                onError = onError,
            )
        }

        /**
         * 从 [Reader] 加载
         *
         * @param reader Reader
         * @param type 类型
         * @param concurrent 是否支持并发
         * @return [Configuration]
         */
        fun loadFromReader(reader: Reader, type: Type = Type.YAML, concurrent: Boolean = true): Configuration {
            val format = type.newFormat()
            val configFile = ConfigFile(if (concurrent) format.createConcurrentConfig() else format.createConfig { LinkedHashMap() })
            configFile.loadFromReader(reader)
            return configFile
        }

        /**
         * 从字符串加载
         *
         * @param contents 字符串
         * @param type 类型
         * @param concurrent 是否支持并发
         * @return [Configuration]
         */
        fun loadFromString(contents: String, type: Type = Type.YAML, concurrent: Boolean = true): Configuration {
            val format = type.newFormat()
            val configFile = ConfigFile(if (concurrent) format.createConcurrentConfig() else format.createConfig { LinkedHashMap() })
            configFile.loadFromString(contents)
            return configFile
        }

        /**
         * 从 [InputStream] 加载
         *
         * @param inputStream 输入流
         * @param type 类型
         * @param concurrent 是否支持并发
         * @return [Configuration]
         */
        fun loadFromInputStream(inputStream: InputStream, type: Type = Type.YAML, concurrent: Boolean = true): Configuration {
            val format = type.newFormat()
            val configFile = ConfigFile(if (concurrent) format.createConcurrentConfig() else format.createConfig { LinkedHashMap() })
            configFile.loadFromInputStream(inputStream)
            return configFile
        }

        /**
         * 从另一个含有 "saveToString" 方法的配置文件对象加载
         *
         * @param otherConfig 对象
         * @param type 类型
         * @param concurrent 是否支持并发
         * @return [Configuration]
         */
        fun loadFromOther(otherConfig: Any, type: Type = Type.YAML, concurrent: Boolean = true): Configuration {
            if (otherConfig is ConfigSection) {
                otherConfig.copyTo(type, concurrent)?.let { return it }
            }
            return try {
                loadFromString(otherConfig.invokeMethod<String>("saveToString")!!, type, concurrent)
            } catch (ex: NoSuchMethodException) {
                try {
                    loadFromString(otherConfig.toString(), type, concurrent)
                } catch (ex: Throwable) {
                    throw IllegalStateException("Could not load configuration from other configuration", ex)
                }
            }
        }

        /**
         * 反序列化
         *
         * @param ignoreConstructor 是否忽略构造函数
         * @return T
         */
        inline fun <reified T> ConfigurationSection.toObject(ignoreConstructor: Boolean = false): T {
            return deserialize(this, ignoreConstructor)
        }

        /**
         * 获取值并反序列化
         *
         * @param key 键
         * @param ignoreConstructor 是否忽略构造函数
         * @return T
         */
        inline fun <reified T> ConfigurationSection.getObject(key: String, ignoreConstructor: Boolean = false): T {
            return deserialize(getConfigurationSection(key) ?: error("Not a section"), ignoreConstructor)
        }

        /**
         * 获取值并反序列化
         *
         * @param key 键
         * @param obj 原始对象
         * @param ignoreConstructor 是否忽略构造函数
         * @return T
         */
        fun <T> ConfigurationSection.getObject(key: String, obj: T, ignoreConstructor: Boolean = false): T {
            return deserialize(getConfigurationSection(key) ?: error("Not a section"), obj, ignoreConstructor)
        }

        /**
         * 序列化并写入配置文件
         *
         * @param key 键
         * @param obj 对象
         */
        fun ConfigurationSection.setObject(key: String, obj: Any) {
            set(key, serialize(obj, type))
        }

        /**
         * 序列化
         *
         * @param obj 对象
         * @param type 类型
         * @param concurrent 是否支持并发
         * @return [ConfigurationSection]
         */
        fun serialize(obj: Any, type: Type = Type.YAML, concurrent: Boolean = true): ConfigurationSection {
            val format = type.newFormat()
            val config = if (concurrent) format.createConcurrentConfig() else format.createConfig { LinkedHashMap() }
            ObjectConverter().toConfig(obj, config)
            return ConfigSection(config)
        }

        /**
         * 反序列化
         *
         * @param section [ConfigurationSection]
         * @param ignoreConstructor 是否忽略构造函数
         * @return T
         */
        inline fun <reified T> deserialize(section: ConfigurationSection, ignoreConstructor: Boolean = false): T {
            return deserialize(section, T::class.java, ignoreConstructor)
        }

        /**
         * 按目标类型反序列化（非 inline，避免将重定位前的 nightconfig ObjectConverter 内联进消费插件字节码）
         */
        @Suppress("UNCHECKED_CAST")
        fun <T> deserialize(section: ConfigurationSection, clazz: Class<T>, ignoreConstructor: Boolean = false): T {
            val instance = if (ignoreConstructor) clazz.unsafeInstance() as T else clazz.invokeConstructor()
            ObjectConverter(ignoreConstructor).toObject((section as ConfigSection).root, instance)
            return instance
        }

        /**
         * 反序列化
         *
         * @param section [ConfigurationSection]
         * @param obj 原始对象
         * @param ignoreConstructor 是否忽略构造函数
         * @return T
         */
        fun <T> deserialize(section: ConfigurationSection, obj: T, ignoreConstructor: Boolean = false): T {
            ObjectConverter(ignoreConstructor).toObject((section as ConfigSection).root, obj)
            return obj
        }

        /**
         * 从 Map 加载 [ConfigurationSection]
         *
         * @param map [Map]
         * @param type 类型
         * @param concurrent 是否支持并发
         * @return [ConfigurationSection]
         */
        fun fromMap(map: Map<*, *>, type: Type = Type.YAML, concurrent: Boolean = true): ConfigurationSection {
            val empty = empty(type, concurrent)
            map.forEach { (k, v) -> empty[k.toString()] = v }
            return empty
        }

        /**
         * 从文件获取类型
         *
         * @param file 文件
         * @param def 默认类型
         * @return [Type]
         */
        fun getTypeFromFile(file: File, def: Type = Type.YAML): Type {
            return getTypeFromExtension(file.extension, def)
        }

        /**
         * 从文件扩展名获取类型
         *
         * @param extension 扩展名
         * @param def 默认类型
         * @return [Type]
         */
        fun getTypeFromExtension(extension: String, def: Type = Type.YAML): Type {
            return getTypeFromExtensionOrNull(extension) ?: def
        }

        /**
         * 从文件扩展名获取类型
         *
         * @param extension 扩展名
         * @return [Type]
         */
        fun getTypeFromExtensionOrNull(extension: String): Type? {
            return when (extension) {
                "yaml", "yml" -> Type.YAML
                "toml", "tml" -> Type.TOML
                "json" -> Type.JSON
                "conf" -> Type.HOCON
                else -> null
            }
        }
    }
}

package taboolib.module.configuration

import com.electronwill.nightconfig.core.AbstractConfig
import com.electronwill.nightconfig.core.CommentedConfig
import com.electronwill.nightconfig.core.Config
import com.electronwill.nightconfig.core.EnumGetMethod
import com.electronwill.nightconfig.core.NullObject
import taboolib.common.util.asList
import taboolib.common.util.decodeUnicode
import taboolib.common5.Coerce
import taboolib.library.configuration.ConfigurationSection
import taboolib.module.configuration.util.Commented
import taboolib.module.configuration.util.CommentedList

/**
 * TabooLib
 * taboolib.module.configuration.TomlSection
 *
 * @author mac
 * @since 2021/11/21 11:00 下午
 */
open class ConfigSection(var root: Config, override var name: String = "", override val parent: ConfigurationSection? = null) : ConfigurationSection {

    override val primitiveConfig: Any
        get() = root

    override val type: Type
        get() = Type.getType(root.configFormat())

    override fun getKeys(deep: Boolean): Set<String> {
        val keys = LinkedHashSet<String>()
        fun process(map: Map<String, Any?>, parent: String = "") {
            map.forEach { (k, v) ->
                if (v is Config) {
                    if (deep) {
                        process(v.valueMap(), "$parent$k.")
                    } else {
                        keys += "$parent$k"
                    }
                } else {
                    keys += "$parent$k"
                }
            }
        }
        process(root.valueMap())
        return keys
    }

    override fun contains(path: String): Boolean {
        return root.contains(path)
    }

    override fun isSet(path: String): Boolean {
        return root.contains(path)
    }

    override fun get(path: String): Any? {
        return get(path, null)
    }

    @Suppress("UNCHECKED_CAST")
    override fun get(path: String, def: Any?): Any? {
        // 不知道为什么大家都喜欢用 getConfigurationSection("")
        // 感觉都是一个师傅教的
        if (path.isEmpty()) {
            return this
        }
        var name = path
        var parent: ConfigurationSection? = null
        if (path.contains('.')) {
            name = path.substringAfterLast('.')
            parent = getConfigurationSection(path.substringBeforeLast('.').substringAfterLast('.'))
        }
        // @formatter:off
        return when (val value = root.getOrElse(path, def)) {
            is Config -> ConfigSection(value, name, parent)
            // 理论是无法获取到 Map 类型
            // 因为在 set 方法中 Map 会被转换为 Config 类型
            is Map<*, *> -> {
                val subConfig = root.createSubConfig() as AbstractConfig
                subConfig.valueMap() += value as Map<String, Any?>
                ConfigSection(subConfig, name, parent)
            }
            else -> unwrap(value)
        }
        // @formatter:on
    }

    override fun set(path: String, value: Any?) {
        // @formatter:off
        when {
            value == null -> root.remove(path)
            value is List<*> -> root.set(path, unwrap(value, this))
            value is Collection<*> && value !is List<*> -> set(path, value.toList())
            value is ConfigurationSection -> set(path, value.getNightConfig())
            value is Map<*, *> -> set(path, value.toNightConfig(this))
            value is Commented -> {
                set(path, value.value)
                setComment(path, value.comment)
            }
            value is CommentedList -> {
                set(path, value.value)
                setComments(path, value.comment)
            }
            else -> root.set<Any>(path, value)
        }
        // @formatter:on
    }

    override fun getString(path: String): String? {
        val value = get(path) ?: return null
        return if (value is List<*>) value.joinToString("\n") else value.toString()
    }

    override fun getString(path: String, def: String?): String? {
        return getString(path) ?: def
    }

    override fun isString(path: String): Boolean {
        return get(path) is String
    }

    override fun getInt(path: String): Int {
        return Coerce.toInteger(get(path))
    }

    override fun getInt(path: String, def: Int): Int {
        return Coerce.toInteger(get(path) ?: def)
    }

    override fun isInt(path: String): Boolean {
        val value = get(path)
        return value is Long || value is Int
    }

    override fun getBoolean(path: String): Boolean {
        return Coerce.toBoolean(get(path))
    }

    override fun getBoolean(path: String, def: Boolean): Boolean {
        return Coerce.toBoolean(get(path) ?: def)
    }

    override fun isBoolean(path: String): Boolean {
        return get(path) is Boolean
    }

    override fun getDouble(path: String): Double {
        return Coerce.toDouble(get(path))
    }

    override fun getDouble(path: String, def: Double): Double {
        return Coerce.toDouble(get(path) ?: def)
    }

    override fun isDouble(path: String): Boolean {
        return get(path) is Double
    }

    override fun getLong(path: String): Long {
        return Coerce.toLong(get(path))
    }

    override fun getLong(path: String, def: Long): Long {
        return Coerce.toLong(get(path) ?: def)
    }

    override fun isLong(path: String): Boolean {
        return get(path) is Long
    }

    override fun getList(path: String): List<*>? {
        return (get(path) as? List<*>)?.map { unwrap(it) }
    }

    override fun getList(path: String, def: List<*>?): List<*>? {
        return get(path) as? List<*> ?: def
    }

    override fun isList(path: String): Boolean {
        return get(path) is List<*>
    }

    override fun getStringList(path: String): List<String> {
        return when (val value = get(path)) {
            is List<*> -> value.map { unwrap(it).toString() }
            null -> emptyList()
            else -> value.asList()
        }
    }

    override fun getIntegerList(path: String): List<Int> {
        return getList(path)?.map { Coerce.toInteger(it) } ?: emptyList()
    }

    override fun getBooleanList(path: String): List<Boolean> {
        return getList(path)?.map { Coerce.toBoolean(it) } ?: emptyList()
    }

    override fun getDoubleList(path: String): List<Double> {
        return getList(path)?.map { Coerce.toDouble(it) } ?: emptyList()
    }

    override fun getFloatList(path: String): List<Float> {
        return getList(path)?.map { Coerce.toFloat(it) } ?: emptyList()
    }

    override fun getLongList(path: String): List<Long> {
        return getList(path)?.map { Coerce.toLong(it) } ?: emptyList()
    }

    override fun getByteList(path: String): List<Byte> {
        return getList(path)?.map { Coerce.toByte(it) } ?: emptyList()
    }

    override fun getCharacterList(path: String): List<Char> {
        return getList(path)?.map { Coerce.toChar(it) } ?: emptyList()
    }

    override fun getShortList(path: String): List<Short> {
        return getList(path)?.map { Coerce.toShort(it) } ?: emptyList()
    }

    override fun getMapList(path: String): List<Map<*, *>> {
        return getList(path)?.filterIsInstance<Map<*, *>>() ?: emptyList()
    }

    override fun getConfigurationSection(path: String): ConfigurationSection? {
        return get(path) as? ConfigurationSection
    }

    override fun isConfigurationSection(path: String): Boolean {
        return get(path) is ConfigurationSection
    }

    override fun <T : Enum<T>> getEnum(path: String, type: Class<T>): T? {
        return root.getEnum(path, type)
    }

    override fun <T : Enum<T>> getEnumList(path: String, type: Class<T>): List<T> {
        return getStringList(path).mapNotNull { EnumGetMethod.NAME_IGNORECASE.get(it, type) }
    }

    override fun createSection(path: String): ConfigurationSection {
        val subConfig = root.createSubConfig()
        set(path, subConfig)
        var name = path
        var parent: ConfigurationSection? = null
        if (path.contains('.')) {
            name = path.substringAfterLast('.')
            parent = getConfigurationSection(path.substringBeforeLast('.').substringAfterLast('.'))
        }
        return ConfigSection(subConfig, name, parent)
    }

    override fun toMap(): Map<String, Any?> {
        fun process(map: Map<String, Any?>): Map<String, Any?> {
            val newMap = LinkedHashMap<String, Any?>()
            map.forEach { (k, v) -> newMap[k] = unwrap(v) }
            return newMap
        }
        return process(root.valueMap())
    }

    override fun getComment(path: String): String? {
        return (root as? CommentedConfig)?.getComment(path)
    }

    override fun getComments(path: String): List<String> {
        return getComment(path)?.lines() ?: emptyList()
    }

    override fun setComment(path: String, comment: String?) {
        (root as? CommentedConfig)?.setComment(path, if (comment?.isBlank() == true) null else comment)
    }

    override fun setComments(path: String, comments: List<String>) {
        return setComment(path, comments.joinToString("\n"))
    }

    override fun addComments(path: String, comments: List<String>) {
        getComments(path).toMutableList().apply {
            addAll(comments)
            setComments(path, this)
        }
    }

    override fun getValues(deep: Boolean): Map<String, Any?> {
        return getKeys(deep).associateWith { get(it) }
    }

    override fun toString(): String {
        return root.configFormat().createWriter().writeToString(root)
    }

    override fun clear() {
        root.clear()
    }

    internal fun copyTo(type: Type, concurrent: Boolean): ConfigFile? {
        val format = type.newFormat()
        fun supports(value: Any?): Boolean = when (value) {
            null, NullObject.NULL_OBJECT -> true
            is Config -> value.valueMap().values.all(::supports)
            is List<*> -> value.all(::supports)
            else -> format.supportsType(value.javaClass)
        }
        if (!supports(root)) {
            return null
        }
        fun copy(src: Config, dst: Config) {
            fun copyValue(value: Any?): Any? = when (value) {
                is Config -> dst.createSubConfig().also { copy(value, it) }
                is List<*> -> value.mapTo(ArrayList(value.size), ::copyValue)
                else -> value
            }
            val dstMap = dst.valueMap()
            src.valueMap().forEach { (k, v) -> dstMap[k] = copyValue(v) }
            if (src is CommentedConfig && dst is CommentedConfig && src.commentMap().isNotEmpty()) {
                dst.commentMap().putAll(src.commentMap())
            }
        }
        val target = if (concurrent) format.createConcurrentConfig() else format.createConfig { LinkedHashMap() }
        copy(root, target)
        return ConfigFile(target)
    }

    companion object {

        internal fun ConfigurationSection.getNightConfig(): Config {
            return if (this is ConfigSection) root else error("Not supported")
        }

        internal fun Map<*, *>.toNightConfig(parent: ConfigSection): Config {
            return toNightConfig(parent.root, java.util.IdentityHashMap())
        }

        internal fun Map<*, *>.toNightConfig(parent: Config): Config {
            return toNightConfig(parent, java.util.IdentityHashMap())
        }

        private fun Map<*, *>.toNightConfig(parent: Config, visiting: java.util.IdentityHashMap<Any, Boolean>): Config {
            val section = ConfigSection(parent.createSubConfig())
            if (visiting.put(this, true) != null) {
                return section.root
            }
            try {
                forEach { (k, v) ->
                    val key = k.toString()
                    when {
                        v is Map<*, *> -> {
                            if (!visiting.containsKey(v)) {
                                section.root.set<Any>(key, v.toNightConfig(section.root, visiting))
                            }
                        }
                        v is List<*> -> {
                            if (!visiting.containsKey(v)) {
                                section.root.set<Any>(key, unwrap(v, section, visiting))
                            }
                        }
                        v is Collection<*> && v !is List<*> -> {
                            if (visiting.put(v, true) == null) {
                                try {
                                    section.root.set<Any>(key, unwrap(v.toList(), section, visiting))
                                } finally {
                                    visiting.remove(v)
                                }
                            }
                        }
                        else -> section[key] = v
                    }
                }
            } finally {
                visiting.remove(this)
            }
            return section.root
        }

        /**
         * 解包
         * 要么变为原始类型，要么变成 Map
         */
        fun unwrap(v: Any?): Any? {
            return when (v) {
                "~", "null" -> null
                "''", "\"\"" -> ""
                else -> when (v) {
                    is ConfigSection -> v.toMap()
                    is ConfigurationSection -> unwrap(v.getNightConfig())
                    is Config -> unwrap(v.valueMap())
                    is Collection<*> -> v.map { unwrap(it) }
                    is Map<*, *> -> LinkedHashMap<Any?, Any?>(v.size).apply {
                        v.forEach { (k, value) -> put(k, unwrap(value)) }
                    }
                    is String -> v.decodeUnicode()
                    else -> v
                }
            }
        }

        fun unwrap(list: List<*>, parent: ConfigSection): List<*> {
            if (list.none { it is Collection<*> || it is ConfigurationSection || it is Map<*, *> }) {
                return ArrayList(list)
            }
            return unwrap(list, parent, java.util.IdentityHashMap())
        }

        private fun unwrap(list: List<*>, parent: ConfigSection, visiting: java.util.IdentityHashMap<Any, Boolean>): List<*> {
            if (visiting.put(list, true) != null) {
                return emptyList<Any?>()
            }
            try {
                val result = ArrayList<Any?>(list.size)
                for (value in list) {
                    when {
                        value == null -> result.add(null)
                        value is List<*> -> if (!visiting.containsKey(value)) result.add(unwrap(value, parent, visiting))
                        value is Collection<*> -> if (visiting.put(value, true) == null) {
                            try {
                                result.add(unwrap(value.toList(), parent, visiting))
                            } finally {
                                visiting.remove(value)
                            }
                        }
                        value is ConfigurationSection -> result.add(value.getNightConfig())
                        value is Map<*, *> -> if (!visiting.containsKey(value)) result.add(value.toNightConfig(parent.root, visiting))
                        else -> result.add(value)
                    }
                }
                return result
            } finally {
                visiting.remove(list)
            }
        }
    }
}

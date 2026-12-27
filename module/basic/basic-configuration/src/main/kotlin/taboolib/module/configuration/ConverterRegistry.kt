package taboolib.module.configuration

import com.electronwill.nightconfig.core.conversion.Converter
import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * 全局 Converter 注册表
 *
 * 用于注册和获取类型转换器，避免在每个字段上都添加 @Conversion 注解
 */
object ConverterRegistry {

    private val defaultConverters = ConcurrentHashMap<Class<*>, Converter<*, *>>()
    private val fallbackConverters = ConcurrentHashMap<Class<*>, Converter<*, *>>()
    private val CONVERTERS_KEY = ContextKey.of<ConcurrentHashMap<Class<*>, Converter<*, *>>>("ConverterRegistry.converters")

    init {
        // 注册默认的转换器
        defaultConverters[Map::class.java] = MapConverter()
        defaultConverters[UUID::class.java] = UUIDConverter()
    }

    private fun scopedConverters(createIfMissing: Boolean): ConcurrentHashMap<Class<*>, Converter<*, *>>? {
        val ctx = TabooLib.activeContextOrNull() ?: return fallbackConverters
        if (!createIfMissing) {
            return ctx.get(CONVERTERS_KEY)
        }
        return ctx.getOrPut(CONVERTERS_KEY) {
            ConcurrentHashMap<Class<*>, Converter<*, *>>().also { map ->
                ctx.registerCloseableOnce(CONVERTERS_KEY, AutoCloseable { map.clear() })
            }
        }
    }

    /**
     * 注册一个转换器
     *
     * @param type 要转换的类型
     * @param converter 转换器实例
     */
    fun <T> register(type: Class<T>, converter: Converter<T, *>) {
        scopedConverters(createIfMissing = true)!![type] = converter
    }

    /**
     * 获取指定类型的转换器
     *
     * @param type 类型
     * @return 转换器，如果没有注册则返回 null
     */
    @Suppress("UNCHECKED_CAST")
    fun <T> getConverter(type: Class<*>): Converter<T, Any>? {
        val ctx = TabooLib.activeContextOrNull()
        if (ctx != null) {
            ctx.get(CONVERTERS_KEY)?.let { scoped ->
                findInMap<T>(scoped, type)?.let { return it }
            }
        }
        if (fallbackConverters.isNotEmpty()) {
            findInMap<T>(fallbackConverters, type)?.let { return it }
        }
        return findInMap(defaultConverters, type)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> findInMap(map: Map<Class<*>, Converter<*, *>>, type: Class<*>): Converter<T, Any>? {
        // 精确匹配
        map[type]?.let { return it as Converter<T, Any> }
        // 检查是否是接口或父类匹配
        for ((registeredType, converter) in map) {
            if (registeredType.isAssignableFrom(type)) {
                return converter as Converter<T, Any>
            }
        }
        return null
    }

    /**
     * 检查是否有注册的转换器
     *
     * @param type 类型
     * @return 是否有转换器
     */
    fun hasConverter(type: Class<*>): Boolean {
        return getConverter<Any>(type) != null
    }
}

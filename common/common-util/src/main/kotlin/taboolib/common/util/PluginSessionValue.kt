package taboolib.common.util

import taboolib.common.TabooLib
import java.lang.invoke.MethodHandles
import kotlin.reflect.KProperty

/**
 * 随写入插件卸载而清空的单值委托，适用于宿主只接受一个实现的扩展点。
 * 新值接管后，旧插件卸载不会清除它。
 *
 * 归属解析优先使用值的运行时类所属插件，当值属于声明方自身或 JDK/共享类型时回退当前线程上下文。
 *
 * ```kotlin
 * var opener: (() -> Unit)? by pluginSession()
 * opener = ::openMenu
 * opener?.invoke()
 * ```
 */
class PluginSessionValue<T : Any> @PublishedApi internal constructor(
    private val ownerClass: Class<*>? = null,
) {

    /** 兼容无参构造调用。 */
    constructor() : this(null)

    /** 单值沿用会话表的覆盖与卸载规则。 */
    private val slot = PluginSessionMap<Unit, T>()

    operator fun getValue(thisRef: Any?, property: KProperty<*>): T? = slot[Unit]

    operator fun setValue(thisRef: Any?, property: KProperty<*>, value: T?) {
        if (value == null) {
            slot.remove(Unit)
        } else {
            val holder = ownerClass ?: thisRef?.javaClass
            slot.put(Unit, value, TabooLib.requireSessionOwner(value.javaClass, holder))
        }
    }
}

/** 创建随写入插件卸载自动清空的单值属性委托。 */
@Suppress("NOTHING_TO_INLINE")
inline fun <T : Any> pluginSession(): PluginSessionValue<T> {
    return PluginSessionValue(MethodHandles.lookup().lookupClass())
}

package taboolib.common.util

import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import java.lang.invoke.MethodHandles

/**
 * 随写入插件卸载而自动清理的集合。
 *
 * 元素按 Set 的相等性规则去重。多个插件添加相等的元素时，只有首次添加成功，
 * 元素仍随首次添加它的插件一起卸载。需要同名覆盖时请使用 [PluginSessionMap]。
 *
 * ```kotlin
 * val handlers = PluginSessionSet<() -> Unit>()
 * handlers += { println("hello") }
 * handlers.forEach { it() }
 * ```
 *
 * @param T 元素类型，存放期间需保持稳定的 equals 和 hashCode
 */
@Suppress("NOTHING_TO_INLINE")
class PluginSessionSet<T : Any> : AbstractSet<T>() {

    /** 元素本身就是键，复用会话表的归属判断和卸载逻辑。 */
    private val members = PluginSessionMap<T, Unit>()

    /** 当前元素数量。 */
    override val size: Int
        get() = members.size

    /** 判断集合中是否存在相等的元素。 */
    override fun contains(element: T): Boolean {
        return element in members
    }

    /** 遍历调用时的只读快照，遍历期间增删元素不会影响本次迭代。 */
    override fun iterator(): Iterator<T> {
        return members.keys.iterator()
    }

    /**
     * 以写入代码所属的插件为所有者添加元素。跨插件封装此操作的入口也需要内联。
     *
     * @return 首次添加时返回 true，重复添加时返回 false
     * @throws IllegalStateException 调用方没有可用的插件上下文，或插件已经卸载
     */
    inline fun add(element: T): Boolean {
        val owner = TabooLib.requireSessionOwner(MethodHandles.lookup().lookupClass())
        return add(element, owner)
    }

    /**
     * 显式指定负责该元素的插件，适用于 Java 调用和无法内联的跨插件入口。
     *
     * @param owner 写入插件的上下文，关闭时自动移除它添加的元素
     * @return 首次添加时返回 true，重复添加时返回 false
     * @throws IllegalStateException 指定的插件已经卸载
     */
    fun add(element: T, owner: PluginContext): Boolean {
        return members.write(element, Unit, owner, onlyAbsent = true) == null
    }

    /** 使用 `handlers += handler` 添加元素，重复添加不改变归属。 */
    inline operator fun plusAssign(element: T) {
        add(element)
    }

    /** 主动移除相等的元素，不区分调用插件。元素存在时返回 true。 */
    fun remove(element: T): Boolean {
        return members.remove(element) != null
    }

    /** 使用 `handlers -= handler` 提前移除元素。 */
    operator fun minusAssign(element: T) {
        remove(element)
    }

    /** 清空所有插件的元素并摘除卸载回调，之后仍可继续添加。 */
    fun clear() {
        members.clear()
    }
}

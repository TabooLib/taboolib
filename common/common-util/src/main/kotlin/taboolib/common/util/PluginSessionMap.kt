package taboolib.common.util

import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import java.lang.invoke.MethodHandles
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 随写入插件卸载而自动清理的键值表。
 *
 * 宿主可以长期持有这张表。每个插件只负责自己的条目，无需保存注销句柄。
 * 同名键由最后一次写入的插件接管，卸载后不会恢复被覆盖的旧值。
 *
 * ```kotlin
 * // 宿主声明扩展点
 * val handlers = PluginSessionMap<String, () -> Unit>()
 *
 * // 轻插件写入，卸载时自动移除
 * handlers["example"] = { println("hello") }
 *
 * // 宿主调用，也可以提前移除
 * handlers["example"]?.invoke()
 * handlers.remove("example")
 * ```
 *
 * 适用于读多写少的小型扩展表。读取无锁，写入时复制当前表。
 * 集合视图是只读快照，长期保存快照会延长旧值的生命周期。
 * 移除条目只释放引用，不调用业务对象的 close 方法。
 *
 * @param onChange 快照发布后在锁外通知变更的键，包括卸载导致的批量移除。
 * 并发通知可能交错，接收方应读取当前表。回调异常向调用方传播，已发布的变更不会回滚。
 * @param K 键类型，存放期间需保持稳定的 equals 和 hashCode
 * @param V 值类型，不允许为空
 */
@Suppress("NOTHING_TO_INLINE")
class PluginSessionMap<K : Any, V : Any>(private val onChange: ((Set<K>) -> Unit)? = null) {

    /** 读线程只访问完整发布的快照，不参与插件归属判断。 */
    @Volatile
    private var snapshot: Map<K, V> = emptyMap()

    /** 按上下文实例区分同一插件的不同加载代。所有写入与卸载共用这把锁。 */
    private val sessions = IdentityHashMap<PluginContext, Session>()

    /** 当前条目数量。 */
    val size: Int
        get() = snapshot.size

    /** 调用时的只读键集合。 */
    val keys: Set<K>
        get() = snapshot.keys

    /** 调用时的只读值集合，可以在遍历期间安全地增删条目。 */
    val values: Collection<V>
        get() = snapshot.values

    /** 调用时的只读键值对集合。 */
    val entries: Set<Map.Entry<K, V>>
        get() = snapshot.entries

    /** 判断当前是否没有任何条目。 */
    fun isEmpty(): Boolean {
        return snapshot.isEmpty()
    }

    /** 判断键是否存在，支持 `key in handlers`。 */
    operator fun contains(key: K): Boolean {
        return snapshot.containsKey(key)
    }

    /** 获取当前值，键不存在时返回 null。 */
    operator fun get(key: K): V? {
        return snapshot[key]
    }

    /** 遍历创建迭代器时的快照，后续写入不会改变本次遍历。 */
    operator fun iterator(): Iterator<Map.Entry<K, V>> {
        return snapshot.iterator()
    }

    /**
     * 以写入代码所属的插件为所有者，支持 `handlers[key] = value`。
     * 跨插件封装此操作的入口也需要内联，否则写入者将是封装方法所在的插件。
     */
    inline operator fun set(key: K, value: V) {
        put(key, value)
    }

    /**
     * 写入并返回旧值。没有旧值时返回 null。
     *
     * @throws IllegalStateException 调用方没有可用的插件上下文，或插件已经卸载
     */
    inline fun put(key: K, value: V): V? {
        val owner = TabooLib.requireSessionOwner(MethodHandles.lookup().lookupClass())
        return put(key, value, owner)
    }

    /**
     * 显式指定负责这条记录的插件，适用于 Java 调用和无法内联的跨插件入口。
     *
     * @param owner 写入插件的上下文，关闭时自动移除仍属于它的条目
     * @return 被覆盖的值，首次写入时返回 null
     * @throws IllegalStateException 指定的插件已经卸载
     */
    fun put(key: K, value: V, owner: PluginContext): V? {
        return write(key, value, owner, onlyAbsent = false)
    }

    /**
     * Map 允许覆盖，Set 只接受首次写入。检查、归属转移与快照发布必须在同一把锁下完成。
     */
    internal fun write(key: K, value: V, owner: PluginContext, onlyAbsent: Boolean): V? {
        val previous = synchronized(sessions) {
            check(!owner.isClosed) { "Plugin already closed: ${owner.pluginId}" }

            val previous = snapshot[key]
            if (onlyAbsent && previous != null) {
                return previous
            }

            // 原生 Map 覆盖时会保留旧键。即使两个键相等，也要释放旧插件提供的键实例。
            val next = LinkedHashMap(snapshot)
            next.remove(key)
            next[key] = value

            // 绑定成功后才能摘除旧归属，防止已关闭的插件覆盖正常工作的条目。
            val session = sessions[owner] ?: createSession(owner)
            if (previous != null) {
                detach(key, session)
            }
            session.keys.add(key)
            snapshot = Collections.unmodifiableMap(next)
            previous
        }
        onChange?.invoke(setOf(key))
        return previous
    }

    /**
     * 主动移除当前条目，不区分调用插件。移除最后一个键时同步摘除对应的卸载回调。
     *
     * @return 被移除的值，键不存在时返回 null
     */
    fun remove(key: K): V? {
        val previous = synchronized(sessions) {
            val previous = snapshot[key] ?: return null
            val next = LinkedHashMap(snapshot)
            next.remove(key)
            detach(key, null)
            snapshot = Collections.unmodifiableMap(next)
            previous
        }
        onChange?.invoke(setOf(key))
        return previous
    }

    /** 清空所有插件的条目并摘除卸载回调，之后仍可继续写入。 */
    fun clear() {
        val removed = synchronized(sessions) {
            if (snapshot.isEmpty()) return
            val keys = snapshot.keys
            for (session in sessions.values) {
                session.handle.close()
            }
            sessions.clear()
            snapshot = emptyMap()
            keys
        }
        onChange?.invoke(removed)
    }

    /**
     * 每个插件在本表只挂一个卸载回调。注册期间可能发生关闭，此时回调会立即执行，
     * 必须复查关闭状态，避免将已经清理过的会话重新放入表中。
     */
    private fun createSession(owner: PluginContext): Session {
        val session = Session()
        session.handle = owner.registerCloseable(session)
        if (owner.isClosed) {
            session.handle.close()
            error("Plugin closed during write: ${owner.pluginId}")
        }
        sessions[owner] = session
        return session
    }

    /** 从原会话移除旧键。同一插件覆盖自己的最后一个键时，复用已经绑定的回调。 */
    private fun detach(key: K, replacement: Session?) {
        val iterator = sessions.values.iterator()
        for (session in iterator) {
            if (!session.keys.remove(key)) {
                continue
            }
            if (session !== replacement && session.keys.isEmpty()) {
                iterator.remove()
                session.handle.close()
            }
            return
        }
    }

    /** 单次插件加载在本表中的全部归属记录。 */
    private inner class Session : AutoCloseable {

        /** 只保留尚未被其他插件接管的键。 */
        val keys = HashSet<K>()

        /** 提前移除全部条目时，用于解除与插件上下文的绑定。 */
        lateinit var handle: AutoCloseable

        /**
         * 卸载回调可能已经进入关闭快照，摘除句柄无法撤回这次调用。
         * 按会话身份确认归属，避免旧回调误删新插件写入的同一对象。
         */
        override fun close() {
            synchronized(sessions) {
                if (!sessions.values.remove(this)) {
                    return
                }
                val next = LinkedHashMap(snapshot)
                for (key in keys) {
                    next.remove(key)
                }
                snapshot = Collections.unmodifiableMap(next)
            }
            onChange?.invoke(Collections.unmodifiableSet(keys))
        }
    }
}

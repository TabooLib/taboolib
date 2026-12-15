package taboolib.module.incision.api

import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/**
 * 按实例身份而非 equals/hashCode 存放附加字段。值和工厂不得反向强引用键。
 * 工厂在本句柄锁内初始化，不应阻塞或递归访问同一字段。close 后句柄不可复用。
 */
class Attachment<K : Any, V : Any> internal constructor(factory: (K) -> V) : AutoCloseable {

    private class Key<K : Any>(key: K, queue: ReferenceQueue<K>? = null) : WeakReference<K>(key, queue) {
        private val hash = System.identityHashCode(key)
        override fun hashCode() = hash
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            val key = get() ?: return false
            return other is Key<*> && key === other.get()
        }
    }

    private val queue = ReferenceQueue<K>()
    private val fields = HashMap<Key<K>, V>()
    private var initializer: ((K) -> V)? = factory

    private fun drain() {
        while (true) {
            val stale = queue.poll() ?: break
            fields.remove(stale)
        }
    }

    @Synchronized
    operator fun get(receiver: K): V {
        val init = checkNotNull(initializer) { "Attachment is closed" }
        drain()
        fields[Key(receiver)]?.let { return it }
        val value = init(receiver)
        checkNotNull(initializer) { "Attachment closed during initialization" }
        fields[Key(receiver, queue)] = value
        return value
    }

    @Synchronized
    operator fun set(receiver: K, value: V) {
        checkNotNull(initializer) { "Attachment is closed" }
        drain()
        fields[Key(receiver, queue)] = value
    }

    @Synchronized
    fun remove(receiver: K): V? {
        drain()
        return fields.remove(Key(receiver))
    }

    val size: Int @Synchronized get() {
        drain()
        return fields.size
    }

    @Synchronized
    override fun close() {
        initializer = null
        fields.clear()
        drain()
    }
}

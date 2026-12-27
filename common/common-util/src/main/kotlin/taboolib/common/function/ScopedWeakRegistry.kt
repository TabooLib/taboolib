package taboolib.common.function

import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 按所属 [PluginContext] 聚合清理的弱引用注册表。
 *
 * 每个上下文仅注册一次关闭回调，实例本身仅以弱引用持有，
 * 避免短生命周期对象被全局静态表或 `PluginContext.closeables` 钉死。
 */
class ScopedWeakRegistry<T : Any>(
    cleanupKeyName: String,
    private val onEvict: (T) -> Unit,
) {

    private class WeakEntry<T : Any>(
        val owner: PluginContext?,
        referent: T,
        queue: ReferenceQueue<T>,
    ) : WeakReference<T>(referent, queue)

    private val cleanupKey = ContextKey.of<Boolean>(cleanupKeyName)
    private val queue = ReferenceQueue<T>()
    private val entries: MutableSet<WeakEntry<T>> = ConcurrentHashMap.newKeySet()

    fun register(item: T, owner: PluginContext?) {
        if (owner != null && owner.isClosed) {
            onEvict(item)
            return
        }
        drainCleared()
        if (owner != null) {
            ensureCleanup(owner)
        }
        val entry = WeakEntry(owner, item, queue)
        entries.add(entry)
        // 发布后再复检关闭状态，避免与并发 PluginContext.close() 交错漏摘除
        if (owner != null && owner.isClosed) {
            entries.remove(entry)
            onEvict(item)
        }
    }

    fun registerUnique(item: T, owner: PluginContext? = null) {
        if (owner != null && owner.isClosed) {
            onEvict(item)
            return
        }
        drainCleared()
        if (containsIdentity(item)) {
            return
        }
        synchronized(this) {
            if (!containsIdentity(item)) {
                register(item, owner)
            }
        }
    }

    fun containsIdentity(item: T): Boolean {
        drainCleared()
        for (entry in entries) {
            if (entry.get() === item) {
                return true
            }
        }
        return false
    }

    fun snapshot(): CopyOnWriteArrayList<T> {
        drainCleared()
        val live = ArrayList<T>(entries.size)
        for (entry in entries) {
            val item = entry.get()
            if (item != null) {
                live.add(item)
            }
        }
        return CopyOnWriteArrayList(live)
    }

    private fun ensureCleanup(ctx: PluginContext) {
        if (ctx.isClosed) {
            return
        }
        if (ctx.putIfAbsent(cleanupKey, java.lang.Boolean.TRUE) == null) {
            ctx.registerCloseableOnce(cleanupKey, AutoCloseable {
                entries.removeIf { entry ->
                    val item = entry.get()
                    if (item == null) {
                        true
                    } else if (entry.owner === ctx) {
                        onEvict(item)
                        true
                    } else {
                        false
                    }
                }
                drainCleared()
            })
        }
    }

    private fun drainCleared() {
        while (true) {
            val cleared = queue.poll() ?: break
            entries.remove(cleared)
        }
    }
}

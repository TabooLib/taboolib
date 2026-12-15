package taboolib.module.incision.api

import taboolib.module.incision.runtime.ShareRuntime
import java.lang.ref.WeakReference

/** 不要求在目标类中实际增加字段。 */
object Incision {

    /** 仅在声明了共享帧的同步 Advice 内可用。非空 namespace 是显式的跨插件协议。 */
    @JvmStatic
    @JvmOverloads
    fun <T> share(name: String, namespace: String = ""): ShareRef<T> = ShareRuntime.reference(name, namespace)

    /** 一个句柄代表一个独立的附加字段。默认归属当前插件，普通 JVM 中退回工厂的定义加载器。 */
    @JvmStatic
    fun <K : Any, V : Any> attachment(factory: (K) -> V): Attachment<K, V> =
        attachment(ShareRuntime.resolveOwner(factory.javaClass.classLoader), factory)

    /** 供 Java 或独立宿主显式指定所有者。 */
    @JvmStatic
    fun <K : Any, V : Any> attachment(owner: ClassLoader, factory: (K) -> V): Attachment<K, V> =
        Attachment(factory).also { ShareRuntime.register(owner, it) }
}

/** 不持有宿主调用或插件的强引用；作用域外访问会失败。 */
class ShareRef<T> internal constructor(frame: MutableMap<Any, Any>, bucket: MutableMap<String, Any>, private val key: String) {
    private val source = WeakReference(frame)
    private val values = WeakReference(bucket)

    private fun checked(): MutableMap<String, Any> {
        val frame = source.get()
        check(frame != null && ShareRuntime.isCurrent(frame)) { "ShareRef is outside its invocation" }
        return checkNotNull(values.get()) { "ShareRef has expired" }
    }

    /** 未赋值时为 null；写入 null 会清空槽。 */
    var value: T?
        @Suppress("UNCHECKED_CAST") get() = checked()[key] as T?
        set(value) {
            if (value == null) checked().remove(key) else checked()[key] = value
        }
}

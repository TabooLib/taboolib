package taboolib.module.incision.runtime

import taboolib.module.incision.api.Attachment
import taboolib.module.incision.api.ShareRef
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.IdentityHashMap

/** 对外协议只传递 JDK Map；每个插件保留自己的 ShareRef 及值类型。 */
internal object ShareRuntime {
    private class Binding(val frame: MutableMap<Any, Any>, val owner: ClassLoader?)
    private val current = ThreadLocal<Binding>()

    private class Access(val type: Class<*>) {
        val lookup: Method? = try {
            type.getMethod("enterShare", String::class.java)
            type.getMethod("exitShare")
            type.getMethod("currentShare", String::class.java)
        } catch (_: NoSuchMethodException) { null }
    }

    @Volatile private var access: Access? = null

    private fun access(): Access {
        val type = CanonicalBridge.shareBridge() ?: Class.forName("io.izzel.incision.bridge.IncisionBridge", false, javaClass.classLoader)
        return access?.takeIf { it.type === type } ?: Access(type).also { access = it }
    }

    fun supported(): Boolean = access().lookup != null

    @Suppress("UNCHECKED_CAST")
    fun frame(signature: String): MutableMap<Any, Any> =
        access().lookup?.invoke(null, signature) as? MutableMap<Any, Any> ?: IdentityHashMap()

    fun <T> withFrame(frame: MutableMap<Any, Any>, owner: ClassLoader?, action: () -> T): T {
        val previous = current.get()
        current.set(Binding(frame, owner))
        return try { action() } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    fun isCurrent(frame: MutableMap<Any, Any>) = current.get()?.frame === frame

    fun validate(name: String, namespace: String) {
        require(name.isNotBlank()) { "Empty @Share name" }
        require(namespace.isEmpty() || namespace.isNotBlank()) { "Empty @Share namespace" }
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> reference(name: String, namespace: String): ShareRef<T> {
        validate(name, namespace)
        val binding = checkNotNull(current.get()) { "Declare @Share or shareInvocation() before reading a slot" }
        val frame = binding.frame
        // 跨 loader 的命名空间以引导类 Class 为稳定身份，再按 String 值区分。
        val bucket = if (namespace.isEmpty()) {
            val owner = binding.owner ?: javaClass.classLoader
            frame.getOrPut(owner) { HashMap<String, Any>() } as MutableMap<String, Any>
        } else {
            val spaces = frame.getOrPut(Map::class.java) { HashMap<String, MutableMap<String, Any>>() }
                as MutableMap<String, MutableMap<String, Any>>
            spaces.getOrPut(namespace) { HashMap() }
        }
        return ShareRef(frame, bucket, name)
    }

    private class Handle(owner: ClassLoader, attachment: Attachment<*, *>) {
        val loader = WeakReference(owner)
        val field = WeakReference(attachment)
    }
    private val handles = ArrayList<Handle>()

    private fun context() = try {
        taboolib.common.TabooLib.activeContextOrNull()
    } catch (_: NoClassDefFoundError) {
        // 无 platform runtime 的 JVM 独立调用。
        null
    }

    fun resolveOwner(fallback: ClassLoader?): ClassLoader =
        current.get()?.owner ?: context()?.pluginClassLoader ?: fallback ?: javaClass.classLoader

    fun register(owner: ClassLoader, field: Attachment<*, *>) {
        synchronized(handles) {
            handles.removeAll { it.loader.get() == null || it.field.get() == null }
            handles.add(Handle(owner, field))
        }
        // attachment 可以在注册任何 Advice 之前创建，独立绑定上下文关闭。
        val ctx = context() ?: return
        if (ctx.pluginClassLoader === owner) {
            val weak = WeakReference(field)
            ctx.addCloseable { weak.get()?.close() }
        }
    }

    fun release(loader: ClassLoader) = closeOwned(loader)
    fun clear() = closeOwned(null)

    private fun closeOwned(loader: ClassLoader?) {
        val closing = mutableListOf<Attachment<*, *>>()
        synchronized(handles) {
            handles.removeAll { handle ->
                val owner = handle.loader.get()
                val field = handle.field.get()
                when {
                    field == null -> true
                    loader == null || owner == null || loader === owner -> { closing += field; true }
                    else -> false
                }
            }
        }
        // 工厂允许创建其他字段，不能在全局注册锁下获取单个字段锁。
        closing.forEach { it.close() }
    }
}

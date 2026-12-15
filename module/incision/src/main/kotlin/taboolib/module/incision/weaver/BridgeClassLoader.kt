package taboolib.module.incision.weaver

import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class BridgeClassLoader private constructor() : ClassLoader(null) {

    companion object {

        val INSTANCE = BridgeClassLoader()

        const val BODIES_SUFFIX = "$\$IncisionBodies"

        fun bodiesClassName(ownerInternalName: String): String {
            return ownerInternalName.replace('/', '.') + BODIES_SUFFIX
        }

        /**
         * 按内容寻址命名单方法伴生类：`owner$$IncisionBodies$<body 摘要>`。
         * 相同方法体得到相同名字，可在插件与安装批次之间复用；方法体变化则得到新类，
         * 不依赖向目标 ClassLoader 中已定义的类追加方法。
         */
        fun bodiesClassName(ownerInternalName: String, digest: String): String {
            return bodiesClassName(ownerInternalName) + "$" + digest
        }

        private val loaderTags = java.util.WeakHashMap<ClassLoader, String>()
        private var nextLoaderTag = 0L

        /**
         * ClassLoader 的进程内唯一短标识（弱键，不阻止 GC）。
         * 不能用 identityHashCode：它不保证唯一，热重载后新旧 loader 撞号会复用链接旧 owner 的伴生类。
         */
        @JvmStatic
        fun loaderTag(loader: ClassLoader): String = synchronized(loaderTags) {
            loaderTags.getOrPut(loader) { java.lang.Long.toString(++nextLoaderTag, 36) }
        }
    }

    private class BodyClassLoader(
        parent: BridgeClassLoader,
        ownerLoader: ClassLoader?,
    ) : ClassLoader(parent) {
        private val bridge: BridgeClassLoader = parent
        private val boundDelegates = CopyOnWriteArrayList<WeakReference<ClassLoader>>().apply {
            if (ownerLoader != null) add(WeakReference(ownerLoader))
        }

        fun define(binaryName: String, bytes: ByteArray): Class<*> =
            defineClass(binaryName, bytes, 0, bytes.size)

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            findLoadedClass(name)?.let { return it }
            val resolved = bridge.loadClassWithSource(name, resolve)
            resolved.sourceDelegate?.let(::recordDelegate)
            return resolved.clazz
        }

        private fun recordDelegate(cl: ClassLoader) {
            for (ref in boundDelegates) {
                if (ref.get() === cl) return
            }
            boundDelegates.add(WeakReference(cl))
        }

        fun dependsOn(cl: ClassLoader): Boolean = boundDelegates.any { it.get() === cl }

        fun hasCollectedDelegate(): Boolean = boundDelegates.any { it.get() == null }
    }

    private data class ResolvedClass(val clazz: Class<*>, val sourceDelegate: ClassLoader?)

    private val definedClasses = ConcurrentHashMap<String, Class<*>>()
    private val delegates = CopyOnWriteArrayList<WeakReference<ClassLoader>>()

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        return loadClassWithSource(name, resolve).clazz
    }

    private fun loadClassWithSource(name: String, resolve: Boolean): ResolvedClass {
        definedClasses[name]?.let { return ResolvedClass(it, null) }
        for (ref in delegates) {
            val cl = ref.get() ?: continue
            try {
                val loaded = cl.loadClass(name)
                // 仅当类实际由该 delegate（而非 bootstrap/system 父类）定义时记为依赖，避免误卸载无关 side-car
                val source = if (loaded.classLoader === cl) cl else null
                return ResolvedClass(loaded, source)
            } catch (_: ClassNotFoundException) {
            }
        }
        return ResolvedClass(super.loadClass(name, resolve), null)
    }

    @JvmOverloads
    fun defineBodies(binaryName: String, bytes: ByteArray, ownerLoader: ClassLoader? = null): Class<*> {
        definedClasses[binaryName]?.let { existing ->
            val loader = existing.classLoader as? BodyClassLoader
            if (loader == null || !loader.hasCollectedDelegate()) {
                return existing
            }
        }
        synchronized(definedClasses) {
            definedClasses[binaryName]?.let { existing ->
                val loader = existing.classLoader as? BodyClassLoader
                if (loader == null || !loader.hasCollectedDelegate()) {
                    return existing
                }
            }
            // 每个 side-car 类使用独立子加载器定义，卸载时移除索引即可完整 GC 并允许重载重定义。
            val cls = BodyClassLoader(this, ownerLoader).define(binaryName, bytes)
            definedClasses[binaryName] = cls
            return cls
        }
    }

    fun unregisterBodies(binaryName: String): Boolean {
        return definedClasses.remove(binaryName) != null
    }

    fun registerDelegate(cl: ClassLoader) {
        for (ref in delegates) {
            if (ref.get() === cl) return
        }
        delegates.add(WeakReference(cl))
    }

    fun unregisterDelegate(cl: ClassLoader) {
        delegates.removeIf { it.get() === cl || it.get() == null }
        // 同步驱逐依赖该 ClassLoader（或已回收 delegate）的 side-car bodies，防止强引用锁死旧 ClassLoader 或重载命中旧类。
        synchronized(definedClasses) {
            definedClasses.entries.removeIf { (_, cls) ->
                val loader = cls.classLoader as? BodyClassLoader ?: return@removeIf false
                loader.dependsOn(cl) || loader.hasCollectedDelegate()
            }
        }
    }

    fun hasBodies(binaryName: String): Boolean = definedClasses.containsKey(binaryName)

    fun cleanup() {
        delegates.removeIf { it.get() == null }
        synchronized(definedClasses) {
            definedClasses.entries.removeIf { (_, cls) ->
                val loader = cls.classLoader as? BodyClassLoader ?: return@removeIf false
                loader.hasCollectedDelegate()
            }
        }
    }

    fun clear() {
        definedClasses.clear()
        delegates.clear()
    }
}

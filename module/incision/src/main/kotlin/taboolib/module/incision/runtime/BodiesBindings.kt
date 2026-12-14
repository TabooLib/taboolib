package taboolib.module.incision.runtime

import taboolib.module.incision.weaver.BridgeClassLoader

/**
 * 运行时签名 → side-car bodies 类名的绑定表。
 *
 * side-car 类按织入代次命名（见 [BridgeClassLoader.bodiesClassName]），同一 owner 在分批安装、
 * 卸载部分重载后会出现多代伴生类。织入成功生成伴生类后由 weaver 以 owner 为单位整体替换绑定，
 * [TheatreDispatcher.resolveBodyInvoker] 只按此表查找当前代次，避免命中缺少新重载的旧类。
 *
 * 绑定按目标类的 defining ClassLoader 弱键隔离；值只保存类名字符串，不强引用 Class，
 * 以免 WeakHashMap 的 value 反向锁死 ClassLoader。
 */
object BodiesBindings {

    private val lock = Any()

    /** loader → (owner internal name → (signature → bodies binary name)) */
    private val byLoader = java.util.WeakHashMap<ClassLoader, HashMap<String, Map<String, String>>>()
    private val nullLoader = HashMap<String, Map<String, String>>()

    private fun ownersOf(loader: ClassLoader?): HashMap<String, Map<String, String>> {
        return if (loader == null) nullLoader else byLoader.getOrPut(loader) { HashMap() }
    }

    /**
     * 以 owner 为单位替换绑定。
     *
     * @param bindings 本次织入计划中每个 body 方法的运行时签名 → bodies 类名
     */
    fun bindOwner(loader: ClassLoader?, owner: String, bindings: Map<String, String>) {
        val previous: Map<String, String>?
        synchronized(lock) {
            val owners = ownersOf(loader)
            previous = if (bindings.isEmpty()) owners.remove(owner) else owners.put(owner, HashMap(bindings))
        }
        val affected = HashSet<String>()
        previous?.keys?.let(affected::addAll)
        affected.addAll(bindings.keys)
        affected.forEach(TheatreDispatcher::invalidateBodyCache)
        // 旧代次若由 BridgeClassLoader 定义且已无签名引用，移除索引以便 GC。
        previous?.values?.toSet()?.minus(bindings.values.toSet())?.forEach { stale ->
            if (!isReferenced(stale)) BridgeClassLoader.INSTANCE.unregisterBodies(stale)
        }
    }

    /** 移除所有 ClassLoader 上该 owner 的绑定（owner 的织入计划被清空时调用）。 */
    fun unbindOwner(owner: String) {
        val removed = ArrayList<Map<String, String>>()
        synchronized(lock) {
            nullLoader.remove(owner)?.let(removed::add)
            byLoader.values.forEach { owners -> owners.remove(owner)?.let(removed::add) }
        }
        for (map in removed) {
            map.keys.forEach(TheatreDispatcher::invalidateBodyCache)
            map.values.toSet().forEach { stale ->
                if (!isReferenced(stale)) BridgeClassLoader.INSTANCE.unregisterBodies(stale)
            }
        }
    }

    /**
     * 查找签名对应的当前 bodies 类名。优先使用 [loader] 自身的绑定；
     * self 可能是其他 ClassLoader 中的子类实例，因此未命中时回退到任意 loader 上的同签名绑定。
     */
    fun lookup(loader: ClassLoader?, owner: String, signature: String): String? {
        synchronized(lock) {
            ownersOf0(loader)?.get(owner)?.get(signature)?.let { return it }
            nullLoader[owner]?.get(signature)?.let { return it }
            for (owners in byLoader.values) {
                owners[owner]?.get(signature)?.let { return it }
            }
            return null
        }
    }

    fun removeLoader(loader: ClassLoader) {
        synchronized(lock) { byLoader.remove(loader) }
    }

    fun clear() {
        synchronized(lock) {
            byLoader.clear()
            nullLoader.clear()
        }
    }

    private fun ownersOf0(loader: ClassLoader?): Map<String, Map<String, String>>? {
        return if (loader == null) nullLoader else byLoader[loader]
    }

    private fun isReferenced(bodiesName: String): Boolean {
        synchronized(lock) {
            if (nullLoader.values.any { bodiesName in it.values }) return true
            return byLoader.values.any { owners -> owners.values.any { bodiesName in it.values } }
        }
    }
}

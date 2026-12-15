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

    /**
     * 绑定版本号。任何绑定变化都会递增；[TheatreDispatcher] 的 body 缓存记录写入时的版本，
     * 版本不一致即视为未命中，避免“查找开始于绑定更新前、写回于失效后”的竞态把旧结果（尤其是负缓存）留住。
     */
    @Volatile
    var version: Long = 0L
        private set

    /** loader → (owner internal name → (signature → bodies binary name)) */
    private val byLoader = java.util.WeakHashMap<ClassLoader, HashMap<String, Map<String, String>>>()
    private val nullLoader = HashMap<String, Map<String, String>>()

    /**
     * owner → 最近一次绑定所在的 defining loader（弱引用）。
     * 静态目标 dispatch 时没有 self，无法从实例反推 owner 的 loader，只能依据最近一次织入的位置；
     * 热重载后新 loader 的织入会覆盖旧值，旧 loader 卸载时随 [removeLoader] 清除。
     */
    private val latestLoader = HashMap<String, java.lang.ref.WeakReference<ClassLoader>>()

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
            if (loader != null) {
                if (bindings.isNotEmpty()) latestLoader[owner] = java.lang.ref.WeakReference(loader)
                else if (latestLoader[owner]?.get() === loader) latestLoader.remove(owner)
            }
            if (previous != bindings) version++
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
            latestLoader.remove(owner)
            byLoader.values.forEach { owners -> owners.remove(owner)?.let(removed::add) }
            if (removed.isNotEmpty()) version++
        }
        for (map in removed) {
            map.keys.forEach(TheatreDispatcher::invalidateBodyCache)
            map.values.toSet().forEach { stale ->
                if (!isReferenced(stale)) BridgeClassLoader.INSTANCE.unregisterBodies(stale)
            }
        }
    }

    /**
     * 查找签名对应的当前 bodies 类名。
     *
     * [loader] 必须是 owner 的 defining loader（见 [TheatreDispatcher] 中按类层次解析的逻辑）。
     * 不回退到其他 loader 的同名绑定：热重载后旧 loader 的伴生类链接的是旧 owner 类，误用会在 CHECKCAST 处失败。
     * 只有织入时拿不到 loader 的绑定（记在 null 下）作为通用回退。
     */
    fun lookup(loader: ClassLoader?, owner: String, signature: String): String? {
        synchronized(lock) {
            ownersOf0(loader)?.get(owner)?.get(signature)?.let { return it }
            return nullLoader[owner]?.get(signature)
        }
    }

    /** 静态目标无 self 时使用：owner 最近一次绑定所在的 loader；无记录或已被回收时返回 null。 */
    fun latestLoaderOf(owner: String): ClassLoader? {
        synchronized(lock) {
            return latestLoader[owner]?.get()
        }
    }

    fun removeLoader(loader: ClassLoader) {
        synchronized(lock) {
            latestLoader.values.removeIf { it.get().let { l -> l == null || l === loader } }
            if (byLoader.remove(loader) != null) version++
        }
    }

    fun clear() {
        synchronized(lock) {
            byLoader.clear()
            nullLoader.clear()
            latestLoader.clear()
            version++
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

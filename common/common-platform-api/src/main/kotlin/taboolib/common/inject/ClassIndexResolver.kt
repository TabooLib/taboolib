package taboolib.common.inject

import org.tabooproject.reflex.AnalyseMode
import org.tabooproject.reflex.ClassAnalyser
import org.tabooproject.reflex.LazyClass
import org.tabooproject.reflex.ReflexClass
import org.tabooproject.reflex.index.ClassIndex
import taboolib.common.TabooLib
import taboolib.common.io.TABOOLIB_INDEX_ENTRY
import taboolib.common.io.clearPluginClassIndexCache
import taboolib.common.io.getPluginClassIndex
import taboolib.common.io.resolvePluginReflexClass
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.io.Closeable
import java.io.InputStream
import java.net.JarURLConnection
import java.net.URLClassLoader
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarFile

/**
 * 共享框架核 + 插件本体的编译期类索引视图与按需 `ReflexClass` 解析缓存。
 */
internal object ClassIndexResolver {

    private val STATE_KEY = ContextKey.of<ContextState>("ClassIndexResolver.state")
    private val CORE_REFLEX_CACHE = ConcurrentHashMap<String, ReflexClass>()
    private val REJECTED = Any()

    @Volatile
    private var coreSnapshot = CoreIndexSnapshot(null, 0, ClassIndex.EMPTY)

    private class CoreIndexSnapshot(
        val loader: ClassLoader?,
        val urlSignature: Int,
        val index: ClassIndex,
    )

    private class ContextState {
        @Volatile
        var indexView: ContextClassIndex? = null

        @Volatile
        var allClasses: Set<ReflexClass>? = null

        // 值为 ReflexClass 或 REJECTED 哨兵，避免 Optional 装箱
        val filteredCache = ConcurrentHashMap<String, Any>()
    }

    private fun stateOf(ctx: PluginContext): ContextState {
        return ctx.getOrPut(STATE_KEY) { ContextState() }
    }

    /** 获取共享框架核（CorePool）已挂载全部模块的合并编译期索引（URL 列表变更时自动刷新）。 */
    fun getCoreIndex(): ClassIndex {
        val coreLoader = TabooLib::class.java.classLoader
        val sig = computeLoaderUrlSignature(coreLoader)
        val current = coreSnapshot
        if (current.loader === coreLoader && current.urlSignature == sig) {
            return current.index
        }
        synchronized(this) {
            val sig2 = computeLoaderUrlSignature(coreLoader)
            val latest = coreSnapshot
            if (latest.loader === coreLoader && latest.urlSignature == sig2) {
                return latest.index
            }
            val loaded = ClassIndex.readAllFromClassLoader(coreLoader, TABOOLIB_INDEX_ENTRY, ClassIndex.currentJvmMajorVersion())
            coreSnapshot = CoreIndexSnapshot(coreLoader, sig2, loaded)
            return loaded
        }
    }

    /** 获取指定插件上下文的双层索引视图（核心或插件索引变更时自动重建）。 */
    fun indexView(ctx: PluginContext): ContextClassIndex {
        val core = getCoreIndex()
        val plugin = getPluginClassIndex(ctx)
        val state = stateOf(ctx)
        val cached = state.indexView
        if (cached != null && cached.core === core && cached.plugin === plugin) {
            return cached
        }
        return ContextClassIndex(core, plugin).also {
            state.indexView = it
            state.allClasses = null
            state.filteredCache.clear()
        }
    }

    /** 获取指定插件上下文的合并编译期索引（共享框架核索引 + 插件本体索引）。 */
    fun getClassIndex(ctx: PluginContext): ClassIndex {
        val view = indexView(ctx)
        return view.merged
    }

    /** 物化并返回指定插件上下文中所有通过准入过滤的类。 */
    fun getClasses(ctx: PluginContext): Set<ReflexClass> {
        val view = indexView(ctx)
        val state = stateOf(ctx)
        state.allClasses?.let { return it }
        val resolved = LinkedHashSet<ReflexClass>()
        openSession(ctx, view, state).use { session ->
            for (name in view.allClassNames) {
                session.resolveFiltered(name)?.let { resolved.add(it) }
            }
        }
        val frozen = Collections.unmodifiableSet(resolved)
        state.allClasses = frozen
        return frozen
    }

    /**
     * 按类名集合批量解析并通过 `@PlatformSide` / `@Requires` 过滤。
     * 仅打开一次插件 JAR 并复用每上下文与共享核缓存，未命中的业务类不会被读取或解析。
     */
    fun resolveFiltered(names: Collection<String>, ctx: PluginContext): List<ReflexClass> {
        if (names.isEmpty()) return emptyList()
        val out = ArrayList<ReflexClass>(names.size)
        openSession(ctx).use { session ->
            for (name in names) {
                session.resolveFiltered(name)?.let { out.add(it) }
            }
        }
        return out
    }

    fun openSession(ctx: PluginContext, view: ContextClassIndex = indexView(ctx)): Session {
        return openSession(ctx, view, stateOf(ctx))
    }

    private fun openSession(ctx: PluginContext, view: ContextClassIndex, state: ContextState): Session {
        return Session(ctx, view, state.filteredCache)
    }

    /** 释放指定插件上下文的全部索引与类解析缓存。 */
    fun clear(ctx: PluginContext) {
        ctx.remove(STATE_KEY)
        clearPluginClassIndexCache(ctx)
    }

    class Session(
        private val ctx: PluginContext,
        private val view: ContextClassIndex,
        private val filteredCache: ConcurrentHashMap<String, Any>,
    ) : Closeable {

        private val coreLoader: ClassLoader = TabooLib::class.java.classLoader
        private val coreFinder = ClassAnalyser.ClassFinder { name -> Class.forName(name, false, coreLoader) }
        private var openJar: JarFile? = null
        private val coreJars = HashMap<String, JarFile>()

        fun resolveFiltered(className: String): ReflexClass? {
            filteredCache[className]?.let { return it as? ReflexClass }
            val rc = loadReflexClass(className)
            val accepted = if (rc != null && ClassFilter.accepts(rc, ctx)) rc else null
            filteredCache.putIfAbsent(className, accepted ?: REJECTED)
            return accepted
        }

        private fun loadReflexClass(className: String): ReflexClass? {
            // 插件本体类优先（防止与 CorePool 同名类冲突），并与 ProjectIndex 共享每上下文解析缓存
            if (view.plugin.contains(className)) {
                return resolvePluginReflexClass(className, ctx) {
                    openJar ?: ctx.jarFile?.let { JarFile(it).also { jf -> openJar = jf } }
                }
            }
            val entry = view.core.entryOf(className) ?: return null
            return CORE_REFLEX_CACHE.computeIfAbsent(className) {
                val path = entry.jarEntryPath()
                val stream = openCoreResource(path)
                    ?: openCoreResource(className.replace('.', '/') + ".class")
                    ?: throw IllegalStateException("Indexed core class bytecode not found: $path")
                val lc = LazyClass.of(className) { Class.forName(className, false, coreLoader) }
                stream.use { input ->
                    ReflexClass(ClassAnalyser.analyseByASM(lc, input, coreFinder), AnalyseMode.ASM_ONLY)
                }
            }
        }

        private fun openCoreResource(path: String): InputStream? {
            val connection = coreLoader.getResource(path)?.openConnection() ?: return null
            connection.useCaches = false
            if (connection !is JarURLConnection || connection.jarFileURL.protocol != "file") return connection.getInputStream()
            val jar = coreJars.getOrPut(connection.jarFileURL.toExternalForm()) { connection.jarFile }
            return jar.getJarEntry(connection.entryName)?.let(jar::getInputStream)
        }

        override fun close() {
            coreJars.values.forEach { runCatching { it.close() } }
            coreJars.clear()
            openJar?.let {
                openJar = null
                runCatching { it.close() }
            }
        }
    }

    private fun computeLoaderUrlSignature(loader: ClassLoader?): Int {
        if (loader !is URLClassLoader) return System.identityHashCode(loader)
        val urls = loader.urLs
        var hash = urls.size
        for (url in urls) {
            hash = 31 * hash + url.toExternalForm().hashCode()
        }
        return hash
    }
}

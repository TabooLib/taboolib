package taboolib.common.io

import org.tabooproject.reflex.AnalyseMode
import org.tabooproject.reflex.ClassAnalyser
import org.tabooproject.reflex.LazyClass
import org.tabooproject.reflex.ReflexClass
import org.tabooproject.reflex.ReflexClassCache
import org.tabooproject.reflex.index.ClassIndex
import taboolib.common.BinaryCache
import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarEntry
import java.util.jar.JarFile

/**
 * 插件与共享核编译期类索引（`META-INF/taboolib/index`）的加载、按需类解析与上下文缓存管理。
 */
object PluginClassIndex {

    /** TabooLib 编译期类索引在 JAR 与类路径中的标准路径。 */
    const val ENTRY_PATH: String = "META-INF/taboolib/index"

    /** 索引命中类子集 `ReflexClassMap` 二进制缓存目录前缀。 */
    const val REFLEX_CACHE_PREFIX: String = "index-reflex/"

    val CONTEXT_KEY = ContextKey.of<ClassIndex>("ProjectIndex.pluginIndex")
    val REFLEX_CACHE_KEY = ContextKey.of<ReflexClassCache>("ProjectIndex.pluginReflexCache")
    val sharedClassesByJar = ConcurrentHashMap<String, Map<String, ReflexClass>>()

    /**
     * 严格读取指定插件本体 JAR 的编译期类索引（`META-INF/taboolib/index`），按 [PluginContext] 缓存；
     * 缺失索引时直接抛错，不做运行期全包扫盘回退。
     */
    fun get(ctx: PluginContext): ClassIndex {
        ctx.get(CONTEXT_KEY)?.let { return it }
        val jarFile = ctx.jarFile
        check(jarFile != null && jarFile.isFile) {
            "PluginContext '${ctx.pluginId}' is missing a valid jarFile; cannot load compile-time '$ENTRY_PATH'."
        }
        val index = ClassIndex.readFromJar(jarFile, ENTRY_PATH, ClassIndex.currentJvmMajorVersion()) ?: throw IllegalStateException(
            "Plugin '${ctx.pluginId}' (${jarFile.name}) is missing compile-time class index '$ENTRY_PATH'. " + "Package the plugin with taboolib-gradle-plugin 3.0.0."
        )
        return ctx.putIfAbsent(CONTEXT_KEY, index) ?: index
    }

    /** 预注入已解析的编译期类索引（如轻插件并行预备阶段），避免挂载期重复打开 JAR。 */
    fun seed(ctx: PluginContext, index: ClassIndex) {
        ctx.putIfAbsent(CONTEXT_KEY, index)
    }

    /** 按索引条目解析并缓存指定插件上下文中的单个类（未命中索引或 JAR 条目缺失时返回 `null`）。 */
    fun resolve(className: String, ctx: PluginContext): ReflexClass? {
        return resolveAll(listOf(className), ctx).firstOrNull()
    }

    /** 供框架内部在单次 [JarFile] 会话中复用同一份每上下文插件 `ReflexClass` 缓存。 */
    fun resolve(className: String, ctx: PluginContext, jarProvider: () -> JarFile?): ReflexClass? {
        val entry = get(ctx).entryOf(className) ?: return null
        return reflexCacheOf(ctx).getOrLoad(className) {
            val jf = jarProvider() ?: return@getOrLoad null
            val loader = ctx.pluginClassLoader ?: TabooLib::class.java.classLoader
            readIndexedClass(jf, entry, loader, PluginClassFinder.of(ctx))
        }
    }

    /** 计算指定上下文的索引命中子集 `BinaryCache` 名称。 */
    fun reflexCacheName(ctx: PluginContext): String {
        return "$REFLEX_CACHE_PREFIX${BinaryCache.cacheIdFor(ctx)}"
    }

    /** 在类加载器创建前（如轻插件并行预备阶段）预读命中子集缓存原始字节。 */
    fun readReflexCacheBytes(pluginId: String, sourcePath: String, jarFile: File): ByteArray? {
        if (!jarFile.isFile || isDevelopmentMode) return null
        return BinaryCache.read("$REFLEX_CACHE_PREFIX${BinaryCache.cacheIdFor(pluginId, sourcePath)}", BinaryCache.cacheVersionFor(jarFile)) { it }
    }

    fun newReflexCache(ctx: PluginContext): ReflexClassCache {
        val name = if (ctx.jarFile?.isFile == true) reflexCacheName(ctx) else null
        return ReflexClassCache(PluginClassFinder.of(ctx)) { cls, ex ->
            TabooLib.warning("Failed to deserialize ReflexClass ${cls ?: "cache"} from '$name': ${ex.message}")
            name?.let(BinaryCache::drop)
        }
    }

    fun reflexCacheOf(ctx: PluginContext): ReflexClassCache {
        return ctx.getOrPut(REFLEX_CACHE_KEY) {
            newReflexCache(ctx).also { cache ->
                if (ctx.jarFile?.isFile == true) {
                    BinaryCache.read(reflexCacheName(ctx), BinaryCache.cacheVersionFor(ctx)) { it }?.let(cache::load)
                }
            }
        }
    }

    fun seedReflexCache(ctx: PluginContext, rawBytes: ByteArray) {
        val cache = newReflexCache(ctx).apply { load(rawBytes) }
        ctx.putIfAbsent(REFLEX_CACHE_KEY, cache)
    }

    /** 幂等将本上下文增量解析出的 `ReflexClass` 子集刷盘至 `BinaryCache`。 */
    fun flushReflexCache(ctx: PluginContext) {
        val jar = ctx.jarFile ?: return
        if (!jar.isFile || isDevelopmentMode) return
        val bytes = ctx.get(REFLEX_CACHE_KEY)?.flushToBytes() ?: return
        BinaryCache.save(reflexCacheName(ctx), BinaryCache.cacheVersionFor(ctx), bytes)
    }

    /**
     * 按索引条目批量解析指定插件上下文中的类：
     * 命中缓存的类直接返回；仅在存在未缓存类时打开一次插件 JAR，未请求的类零读取、零 ASM 解析。
     */
    @Suppress("ConvertTryFinallyToUseCall")
    fun resolveAll(classNames: Collection<String>, ctx: PluginContext): List<ReflexClass> {
        var jar: JarFile? = null
        try {
            return classNames.mapNotNull { name ->
                resolve(name, ctx) {
                    jar ?: ctx.jarFile?.let { JarFile(it) }?.also { jar = it }
                }
            }
        } finally {
            jar?.close()
        }
    }

    /** 释放指定插件上下文缓存的编译期索引与按需解析出的 [ReflexClass]（由 `DISABLE` 阶段调用）。 */
    fun clear(ctx: PluginContext) {
        PluginClassFinder.clear(ctx)
        ctx.remove(REFLEX_CACHE_KEY)
        ctx.remove(CONTEXT_KEY)
    }

    /** 按共享模块的编译期索引读取候选类，按 JAR 文件戳缓存解析结果。 */
    fun sharedCoreClasses(): Map<String, ReflexClass> {
        val jars = PluginScanner.listMountedCoreModuleJars()
        if (jars.isEmpty()) return emptyMap()
        val coreLoader = TabooLib::class.java.classLoader
        val classFinder = ClassAnalyser.ClassFinder { name -> Class.forName(name, false, coreLoader) }
        val runtimeMajor = ClassIndex.currentJvmMajorVersion()
        val merged = LinkedHashMap<String, ReflexClass>()
        for (jarFile in jars) {
            val cacheKey = "${jarFile.absolutePath}|${jarFile.length()}:${jarFile.lastModified()}"
            val perJar = sharedClassesByJar.computeIfAbsent(cacheKey) {
                scanSingleCoreModuleJar(jarFile, coreLoader, classFinder, runtimeMajor)
            }
            merged.putAll(perJar)
        }
        return merged
    }

    fun scanSingleCoreModuleJar(
        jarFile: File,
        coreLoader: ClassLoader,
        classFinder: ClassAnalyser.ClassFinder,
        runtimeMajor: Int,
    ): Map<String, ReflexClass> {
        val found = LinkedHashMap<String, ReflexClass>()
        JarFile(jarFile).use { jar ->
            val resource = jar.getJarEntry(ENTRY_PATH) ?: return emptyMap()
            val index = jar.getInputStream(resource).use { ClassIndex.read(it, runtimeMajor) }
            for (name in index.allClassNames) {
                val entry = index.entryOf(name)!!
                found[name] = checkNotNull(readIndexedClass(jar, entry, coreLoader, classFinder)) {
                    "Indexed class $name missing from $jarFile: ${entry.jarEntryPath()}"
                }
            }
        }
        return if (found.isEmpty()) emptyMap() else found
    }

    /** 在交给 ASM 前报告具体的损坏条目，避免只得到 ClassReader 数组越界。 */
    fun openClassEntry(jar: JarFile, entry: JarEntry): InputStream {
        check(entry.size != 0L) { "Empty class entry: ${jar.name}!/${entry.name}" }
        return jar.getInputStream(entry)
    }

    fun readIndexedClass(
        jar: JarFile,
        entry: ClassIndex.Entry,
        loader: ClassLoader,
        finder: ClassAnalyser.ClassFinder,
    ): ReflexClass? {
        val jarEntry = jar.getJarEntry(entry.jarEntryPath()) ?: return null
        val lc = LazyClass.of(entry.className) { Class.forName(entry.className, false, loader) }
        return openClassEntry(jar, jarEntry).use { input ->
            ReflexClass(ClassAnalyser.analyseByASM(lc, input, finder), AnalyseMode.ASM_ONLY)
        }
    }
}

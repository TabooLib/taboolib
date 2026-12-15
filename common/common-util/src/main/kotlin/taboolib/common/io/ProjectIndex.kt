package taboolib.common.io

import org.tabooproject.reflex.AnalyseMode
import org.tabooproject.reflex.ClassAnalyser
import org.tabooproject.reflex.LazyClass
import org.tabooproject.reflex.ReflexClass
import org.tabooproject.reflex.index.ClassIndex
import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarFile

/** TabooLib 编译期类索引在 JAR 与类路径中的标准路径。 */
const val TABOOLIB_INDEX_ENTRY: String = "META-INF/taboolib/index"

private val PLUGIN_INDEX_KEY = ContextKey.of<ClassIndex>("ProjectIndex.pluginIndex")
private val PLUGIN_REFLEX_CACHE_KEY = ContextKey.of<ConcurrentHashMap<String, ReflexClass>>("ProjectIndex.pluginReflexCache")
private val PLUGIN_CLASS_LOOKUP_KEY = ContextKey.of<ConcurrentHashMap<String, Any>>("ProjectIndex.pluginClassLookup")
private val MISSING_CLASS_SENTINEL = Any()

private class CachedClassNotFoundException(name: String) : ClassNotFoundException(name) {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * 返回绑定在指定 [PluginContext] 上的带负缓存 [ClassAnalyser.ClassFinder]：
 * 同上下文内多次解析不存在的软依赖类（如未安装插件的事件类）时，避免反复穿透服务端插件类加载器组并构造大量堆栈追踪。
 */
fun pluginClassFinder(ctx: PluginContext): ClassAnalyser.ClassFinder {
    val loader = ctx.pluginClassLoader ?: TabooLib::class.java.classLoader
    val lookup = ctx.getOrPut(PLUGIN_CLASS_LOOKUP_KEY) { ConcurrentHashMap() }
    return ClassAnalyser.ClassFinder { name ->
        val cached = lookup[name]
        if (cached != null) {
            if (cached === MISSING_CLASS_SENTINEL) {
                throw CachedClassNotFoundException(name)
            }
            return@ClassFinder cached as Class<*>
        }
        try {
            val loaded = Class.forName(name, false, loader)
            lookup.putIfAbsent(name, loaded)
            loaded
        } catch (ex: ClassNotFoundException) {
            lookup.putIfAbsent(name, MISSING_CLASS_SENTINEL)
            throw ex
        }
    }
}

/**
 * 严格读取指定插件本体 JAR 的编译期类索引（`META-INF/taboolib/index`），按 [PluginContext] 缓存；
 * 缺失索引时直接抛错，不做运行期全包扫盘回退。
 */
fun getPluginClassIndex(ctx: PluginContext): ClassIndex {
    ctx.get(PLUGIN_INDEX_KEY)?.let { return it }
    val jarFile = ctx.jarFile
    check(jarFile != null && jarFile.isFile) {
        "PluginContext '${ctx.pluginId}' is missing a valid jarFile; cannot load compile-time '$TABOOLIB_INDEX_ENTRY'."
    }
    val index = ClassIndex.readFromJar(jarFile, TABOOLIB_INDEX_ENTRY, ClassIndex.currentJvmMajorVersion()) ?: throw IllegalStateException(
        "Plugin '${ctx.pluginId}' (${jarFile.name}) is missing compile-time class index '$TABOOLIB_INDEX_ENTRY'. " + "Package the plugin with taboolib-gradle-plugin 3.0.0."
    )
    return ctx.putIfAbsent(PLUGIN_INDEX_KEY, index) ?: index
}

/**
 * 当前插件本体 JAR 的编译期类索引（按当前 [PluginContext] 路由，零全包扫盘）。
 */
inline val runningClassIndex: ClassIndex
    get() = getPluginClassIndex(TabooLib.callerContext())

/**
 * 按索引条目解析并缓存指定插件上下文中的单个类（未命中索引或 JAR 条目缺失时返回 `null`）。
 */
fun resolveIndexedClass(className: String, ctx: PluginContext): ReflexClass? {
    return resolveIndexedClasses(listOf(className), ctx).firstOrNull()
}

/**
 * 按索引条目批量解析指定插件上下文中的类：
 * 命中缓存的类直接返回；仅在存在未缓存类时打开一次插件 JAR，未请求的类零读取、零 ASM 解析。
 */
@Suppress("ConvertTryFinallyToUseCall")
fun resolveIndexedClasses(classNames: Collection<String>, ctx: PluginContext): List<ReflexClass> {
    var jar: JarFile? = null
    try {
        return classNames.mapNotNull { name ->
            resolvePluginReflexClass(name, ctx) {
                jar ?: ctx.jarFile?.let { JarFile(it) }?.also { jar = it }
            }
        }
    } finally {
        jar?.close()
    }
}

/**
 * 供框架内部在单次 [JarFile] 会话中复用同一份每上下文插件 `ReflexClass` 缓存。
 */
fun resolvePluginReflexClass(className: String, ctx: PluginContext, jarProvider: () -> JarFile?): ReflexClass? {
    val cache = getPluginReflexCache(ctx)
    cache[className]?.let { return it }
    val entry = getPluginClassIndex(ctx).entryOf(className) ?: return null
    val jf = jarProvider() ?: return null
    val loader = ctx.pluginClassLoader ?: TabooLib::class.java.classLoader
    val finder = pluginClassFinder(ctx)
    val parsed = jf.readIndexedClass(entry, loader, finder) ?: return null
    return cache.putIfAbsent(className, parsed) ?: parsed
}

/** 按类级注解全限定名查询指定插件中带有该注解的类（O(1) 索引定位 + 按需解析）。 */
fun getClassesWithAnnotation(annotationName: String, ctx: PluginContext): List<ReflexClass> {
    val names = getPluginClassIndex(ctx).classesWithClassAnnotation(annotationName)
    return resolveIndexedClasses(names, ctx)
}

/** 按类级注解类型查询指定插件中带有该注解的类（O(1) 索引定位 + 按需解析）。 */
fun getClassesWithAnnotation(annotation: Class<out Annotation>, ctx: PluginContext): List<ReflexClass> {
    return getClassesWithAnnotation(annotation.name, ctx)
}

/** 按类、字段或方法任意位置注解全限定名查询指定插件中带有该注解的类（O(1) 索引定位 + 按需解析）。 */
fun getClassesWithAnyAnnotation(annotationName: String, ctx: PluginContext): List<ReflexClass> {
    val names = getPluginClassIndex(ctx).classesWithAnnotation(annotationName)
    return resolveIndexedClasses(names, ctx)
}

/** 按类、字段或方法任意位置注解类型查询指定插件中带有该注解的类（O(1) 索引定位 + 按需解析）。 */
fun getClassesWithAnyAnnotation(annotation: Class<out Annotation>, ctx: PluginContext): List<ReflexClass> {
    return getClassesWithAnyAnnotation(annotation.name, ctx)
}

/** 按直接或间接父类/接口全限定名查询指定插件中的所有子类型（BFS 传递闭包 + 按需解析）。 */
fun getSubClasses(superTypeName: String, ctx: PluginContext): List<ReflexClass> {
    val names = getPluginClassIndex(ctx).subTypesOf(superTypeName)
    return resolveIndexedClasses(names, ctx)
}

/** 按直接或间接父类/接口类型查询指定插件中的所有子类型（BFS 传递闭包 + 按需解析）。 */
fun getSubClasses(superType: Class<*>, ctx: PluginContext): List<ReflexClass> {
    return getSubClasses(superType.name, ctx)
}

/**
 * 查询当前插件中类级标注了 [A] 的类（O(1) 走编译期 [ClassIndex]，避免 `runningClassMapInJar` 全包扫描）。
 */
inline fun <reified A : Annotation> findClassesWithAnnotation(): List<ReflexClass> {
    return getClassesWithAnnotation(A::class.java, TabooLib.callerContext())
}

/**
 * 查询当前插件中类、字段或方法任意位置标注了 [A] 的类（O(1) 走编译期 [ClassIndex]）。
 */
inline fun <reified A : Annotation> findClassesWithAnyAnnotation(): List<ReflexClass> {
    return getClassesWithAnyAnnotation(A::class.java, TabooLib.callerContext())
}

/**
 * 查询当前插件中直接或间接继承/实现 [T] 的子类型（走编译期 [ClassIndex] 继承图）。
 */
inline fun <reified T> findSubClasses(): List<ReflexClass> {
    return getSubClasses(T::class.java, TabooLib.callerContext())
}

/** 释放指定插件上下文缓存的编译期索引与按需解析出的 [ReflexClass]（由 `DISABLE` 阶段调用）。 */
fun clearPluginClassIndexCache(ctx: PluginContext) {
    ctx.remove(PLUGIN_CLASS_LOOKUP_KEY)
    ctx.remove(PLUGIN_REFLEX_CACHE_KEY)
    ctx.remove(PLUGIN_INDEX_KEY)
}

private fun getPluginReflexCache(ctx: PluginContext): ConcurrentHashMap<String, ReflexClass> {
    return ctx.getOrPut(PLUGIN_REFLEX_CACHE_KEY) { ConcurrentHashMap() }
}

private val sharedClassesByJar = ConcurrentHashMap<String, Map<String, ReflexClass>>()

/**
 * 按共享模块的编译期索引读取候选类，按 JAR 文件戳缓存解析结果。
 */
internal fun sharedCoreIndexedClasses(): Map<String, ReflexClass> {
    val jars = listMountedCoreModuleJars()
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

private fun scanSingleCoreModuleJar(
    jarFile: File,
    coreLoader: ClassLoader,
    classFinder: ClassAnalyser.ClassFinder,
    runtimeMajor: Int,
): Map<String, ReflexClass> {
    val found = LinkedHashMap<String, ReflexClass>()
    JarFile(jarFile).use { jar ->
        val resource = jar.getJarEntry(TABOOLIB_INDEX_ENTRY) ?: return emptyMap()
        val index = jar.getInputStream(resource).use { ClassIndex.read(it, runtimeMajor) }
        for (name in index.allClassNames) {
            val entry = index.entryOf(name)!!
            found[name] = checkNotNull(jar.readIndexedClass(entry, coreLoader, classFinder)) {
                "Indexed class $name missing from $jarFile: ${entry.jarEntryPath()}"
            }
        }
    }
    return if (found.isEmpty()) emptyMap() else found
}

/** 在交给 ASM 前报告具体的损坏条目，避免只得到 ClassReader 数组越界。 */
internal fun JarFile.openClassEntry(entry: java.util.jar.JarEntry): java.io.InputStream {
    check(entry.size != 0L) { "Empty class entry: $name!/${entry.name}" }
    return getInputStream(entry)
}

private fun JarFile.readIndexedClass(entry: ClassIndex.Entry, loader: ClassLoader, finder: ClassAnalyser.ClassFinder): ReflexClass? {
    val jarEntry = getJarEntry(entry.jarEntryPath()) ?: return null
    val lc = LazyClass.of(entry.className) { Class.forName(entry.className, false, loader) }
    return openClassEntry(jarEntry).use { input ->
        ReflexClass(ClassAnalyser.analyseByASM(lc, input, finder), AnalyseMode.ASM_ONLY)
    }
}

package taboolib.common.io

import org.tabooproject.reflex.AnalyseMode
import org.tabooproject.reflex.ClassAnalyser
import org.tabooproject.reflex.LazyClass
import org.tabooproject.reflex.ReflexClass
import org.tabooproject.reflex.ReflexClassMap
import taboolib.common.TabooLib
import taboolib.common.BinaryCache
import taboolib.common.runtime.ContextKey
import java.lang.invoke.MethodHandles
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.io.File
import java.lang.ref.SoftReference
import java.net.JarURLConnection
import java.net.URISyntaxException
import java.net.URL
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.jar.JarFile

private val RUNNING_CLASS_MAP_IN_JAR_KEY = ContextKey.of<SoftReference<Map<String, ReflexClass>>>("ProjectScanner.runningClassMapInJar")
private val RUNNING_RESOURCES_IN_JAR_KEY = ContextKey.of<Map<String, ByteArray>>("ProjectScanner.runningResourcesInJar")

/**
 * 获取指定插件上下文本体 JAR 的类映射（按 PluginContext 隔离并软引用缓存，绝不污染全局态）。
 */
fun getRunningClassMapInJar(ctx: PluginContext): Map<String, ReflexClass> {
    val jarFile = ctx.jarFile
    check(jarFile != null && jarFile.exists()) {
        "PluginContext '${ctx.pluginId}' is missing a valid jarFile; refusing to scan wrong JAR."
    }
    val cached = ctx.get(RUNNING_CLASS_MAP_IN_JAR_KEY)?.get()
    if (cached != null) {
        return cached
    }
    synchronized(ctx) {
        val cached2 = ctx.get(RUNNING_CLASS_MAP_IN_JAR_KEY)?.get()
        if (cached2 != null) {
            return cached2
        }
        val loader = ctx.pluginClassLoader ?: TabooLib::class.java.classLoader
        val built = jarFile.toURI().toURL().getClasses(loader, saving = false)
        ctx.put(RUNNING_CLASS_MAP_IN_JAR_KEY, SoftReference(built))
        return built
    }
}

/**
 * 当前插件的所有类（在本体中，按当前 PluginContext 路由）
 */
inline val runningClassMapInJar: Map<String, ReflexClass>
    get() = getRunningClassMapInJar(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

const val CLASS_INDEX_RESOURCE = TABOOLIB_INDEX_ENTRY

/**
 * 收集全服共享 CorePool 中全部挂载的 JAR 文件。
 */
internal fun listMountedCoreModuleJars(): List<File> {
    val cl = TabooLib::class.java.classLoader as? java.net.URLClassLoader ?: return emptyList()
    val result = ArrayList<File>()
    for (url in cl.urLs) {
        if (!"file".equals(url.protocol, ignoreCase = true)) continue
        val f = runCatching { File(url.toURI()) }.getOrNull() ?: continue
        if (f.isFile && f.name.endsWith(".jar", ignoreCase = true)) {
            result += f
        }
    }
    return result
}

/**
 * 计算当前共享 CorePool 挂载 JAR 的轻量版本摘要，供 BinaryCache 联合失效校验。
 */
fun sharedCoreJarsDigest(): String {
    val jars = listMountedCoreModuleJars()
    if (jars.isEmpty()) return ""
    return jars.joinToString(",") { f -> "${f.name}=${f.length()}:${f.lastModified()}" }.digest().take(12)
}

/** 旧候选类 API 使用的共享模块索引类表。 */
fun getSharedCoreInjectClasses(): Map<String, ReflexClass> {
    return sharedCoreIndexedClasses()
}

/** 兼容旧的候选类查询，同名类以插件本体为准。 */
fun scanClassCandidatesForContext(ctx: PluginContext): Map<String, ReflexClass> {
    return getSharedCoreInjectClasses() + getRunningClassMapInJar(ctx)
}

fun serializeCandidateClassMap(classes: Map<String, ReflexClass>): ByteArray {
    return ReflexClassMap.serializeToBytes(classes)
}

fun deserializeCandidateClassMap(bytes: ByteArray, loader: ClassLoader): Map<String, ReflexClass> {
    return ReflexClassMap.deserializeFromBytes(bytes) { name -> Class.forName(name, false, loader) }
}

/**
 * 获取指定插件上下文的类映射（共享核模式下直接扫描该插件自身的 JAR，并通过 ContextKey 软引用缓存）。
 */
fun getRunningClassMap(ctx: PluginContext): Map<String, ReflexClass> {
    return getRunningClassMapInJar(ctx)
}

/**
 * 当前插件的所有类
 */
inline val runningClassMap: Map<String, ReflexClass>
    get() = getRunningClassMap(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

fun getRunningClassNames(ctx: PluginContext): Set<String> {
    return getRunningClassMap(ctx).keys
}

/**
 * 当前插件的所有类名（轻量只读键集，不触发 ReflexClass 反序列化，适用于内部类前缀匹配等场景）
 */
inline val runningClassNames: Set<String>
    get() = getRunningClassNames(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

private val KNOWN_LIBRARY_PACKAGES = arrayOf(
    "taboolib.",
    "kotlin.",
    "kotlinx.",
    "org.jetbrains.",
    "org.intellij.",
    "org.tabooproject.",
    "org.objectweb.asm.",
    "org.apache.",
    "com.google.",
    "io.netty.",
    "org.slf4j.",
    "com.zaxxer.",
    "com.mysql.",
    "org.h2.",
    "org.sqlite.",
    "redis.clients.",
    "io.lettuce.",
    "com.fasterxml.",
    "javax.",
    "jakarta.",
)

private fun isKnownLibraryPackage(name: String): Boolean {
    return KNOWN_LIBRARY_PACKAGES.any { name.startsWith(it) }
}

fun getRunningClassMapWithoutLibrary(ctx: PluginContext): Map<String, ReflexClass> {
    val pkg = ctx.pluginPackage?.trim()?.trimEnd('.')
    return getRunningClassMap(ctx).filterKeys { name ->
        if (name.contains(".library.") || name.contains(".libs.")) {
            return@filterKeys false
        }
        if (!pkg.isNullOrEmpty()) {
            name == pkg || name.startsWith("$pkg.")
        } else {
            !isKnownLibraryPackage(name)
        }
    }
}

/**
 * 当前插件的所有类（排除第三方库）
 */
inline val runningClassMapWithoutLibrary: Map<String, ReflexClass>
    get() = getRunningClassMapWithoutLibrary(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

fun getRunningClasses(ctx: PluginContext): List<ReflexClass> {
    return LinkedList(getRunningClassMap(ctx).values)
}

/**
 * 当前插件的所有类的集合
 */
inline val runningClasses: List<ReflexClass>
    get() = getRunningClasses(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

fun getRunningClassesWithoutLibrary(ctx: PluginContext): List<ReflexClass> {
    return LinkedList(getRunningClassMapWithoutLibrary(ctx).values)
}

/**
 * 当前插件的所有类的集合（排除 TabooLib 第三方库）
 */
inline val runningClassesWithoutLibrary: List<ReflexClass>
    get() = getRunningClassesWithoutLibrary(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

fun getRunningExactClassMap(ctx: PluginContext): Map<String, ReflexClass> {
    return getRunningClassMap(ctx).filter { !it.key.contains('$') && it.key.substringAfterLast('$').toIntOrNull() == null }
}

/**
 * 当前插件的所有类（排除匿名类、内部类）
 */
inline val runningExactClassMap: Map<String, ReflexClass>
    get() = getRunningExactClassMap(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

fun getRunningExactClasses(ctx: PluginContext): List<ReflexClass> {
    return LinkedList(getRunningExactClassMap(ctx).values)
}

/**
 * 当前插件的所有类的集合（排除匿名类、内部类）
 */
inline val runningExactClasses: List<ReflexClass>
    get() = getRunningExactClasses(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

/**
 * 获取指定插件上下文本体 JAR 的资源映射（按 PluginContext 隔离，绝不回退到 L2 common JAR）。
 */
fun getRunningResourcesInJar(ctx: PluginContext): Map<String, ByteArray> {
    val jarFile = ctx.jarFile
    check(jarFile != null && jarFile.exists()) {
        "PluginContext '${ctx.pluginId}' is missing a valid jarFile; refusing to fall back to global TabooLib runningResourcesInJar."
    }
    return ctx.getOrPut(RUNNING_RESOURCES_IN_JAR_KEY) {
        jarFile.toURI().toURL().getResourceView()
    }
}

/**
 * 获取指定插件上下文的全部资源映射。
 */
fun getRunningResources(ctx: PluginContext): Map<String, ByteArray> {
    return getRunningResourcesInJar(ctx)
}

/**
 * 当前插件的所有资源文件（在本体中）
 */
inline val runningResourcesInJar: Map<String, ByteArray>
    get() = getRunningResourcesInJar(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

/**
 * 当前插件的所有资源文件
 */
inline val runningResources: Map<String, ByteArray>
    get() = getRunningResources(TabooLib.contextOf(MethodHandles.lookup().lookupClass()))

/**
 * 运行期动态加载的文件
 */
@Deprecated("6.5 共享核不再支持全局可变加载表，已无实质作用")
val extraLoadedFiles = CopyOnWriteArrayList<File>()

/**
 * 运行期动态加载的类
 */
@Deprecated("6.5 共享核不再支持全局可变加载表，已无实质作用")
var extraLoadedClasses = ConcurrentHashMap<String, ReflexClass>()

/**
 * 运行期动态加载的资源文件
 */
@Deprecated("6.5 共享核不再支持全局可变加载表，已无实质作用")
var extraLoadedResources = ConcurrentHashMap<String, ByteArray>()

internal fun URL.toLocalFile(): File {
    return try {
        File(toURI())
    } catch (_: IllegalArgumentException) {
        File((openConnection() as JarURLConnection).jarFileURL.toURI())
    } catch (_: URISyntaxException) {
        File(path)
    }
}

/**
 * 获取 URL 下的所有类
 */
fun URL.getClasses(classLoader: ClassLoader = ScopedContext.currentOrNull()?.pluginClassLoader ?: TabooLib::class.java.classLoader): Map<String, ReflexClass> {
    return getClasses(classLoader, false)
}

/**
 * 获取 URL 下的所有类（可控制是否写入 Reflex 全局缓存）
 */
fun URL.getClasses(classLoader: ClassLoader, saving: Boolean): Map<String, ReflexClass> {
    val classes = ConcurrentHashMap<String, ReflexClass>()
    val srcFile = toLocalFile()
    // 是文件
    if (srcFile.isFile) {
        val isPrimary = srcFile.absoluteFile == BinaryCache.primarySrcFile.absoluteFile
        val baseDigest = if (isPrimary) BinaryCache.primarySrcDigest else BinaryCache.cachedFileDigest(srcFile)
        val srcVersion = "$baseDigest:${BinaryCache.scanRuntimeTag()}"
        val cacheName = if (isPrimary) {
            srcFile.nameWithoutExtension
        } else {
            "${srcFile.nameWithoutExtension}-${srcFile.absolutePath.digest().take(8)}"
        }
        // 从二进制缓存中读取
        val classMap = BinaryCache.read(cacheName, srcVersion) {
            ReflexClassMap.deserializeFromBytes(it) { name -> Class.forName(name, false, classLoader) }
            // 注意：不再立即添加到 reflexClassCacheMap，延迟到访问时添加
        }
        if (classMap != null) return classMap
        // 从文件中解析（支持 Multi-Release JAR：按当前 JVM 有效版本为每个二进制类名只扫描一次）
        JarFile(srcFile).use { jar ->
            val isMultiRelease = jar.manifest?.mainAttributes?.getValue("Multi-Release")?.equals("true", ignoreCase = true) == true
            val runtimeMajor = BinaryCache.currentJvmMajorVersion()
            val selectedEntries = HashMap<String, Pair<Int, java.util.jar.JarEntry>>()
            val entries = jar.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = entry.name
                if (entry.isDirectory || !name.endsWith(".class")) {
                    continue
                }
                val mrPrefix = taboolib.loader.ModuleLoader.extractMultiReleasePrefix(name)
                val entryVersion: Int
                val internalName: String
                if (mrPrefix.isNotEmpty()) {
                    if (!isMultiRelease) {
                        continue
                    }
                    entryVersion = mrPrefix.substring("META-INF/versions/".length, mrPrefix.length - 1).toIntOrNull() ?: continue
                    if (entryVersion > runtimeMajor) {
                        continue
                    }
                    internalName = name.substring(mrPrefix.length, name.length - 6)
                } else {
                    if (name.startsWith("META-INF/")) {
                        continue
                    }
                    entryVersion = 0
                    internalName = name.substring(0, name.length - 6)
                }
                if (internalName == "module-info") {
                    continue
                }
                val className = internalName.replace('/', '.')
                val prev = selectedEntries[className]
                if (prev == null || entryVersion > prev.first) {
                    selectedEntries[className] = entryVersion to entry
                }
            }
            val classFinder = ClassAnalyser.ClassFinder { name -> Class.forName(name, false, classLoader) }
            // 顺序读取单个 JarFile（ZipFile 内部本就串行加锁），同时避免在插件启动栈上拉起 ForkJoinPool.commonPool
            selectedEntries.entries.forEach { (className, pair) ->
                    val entry = pair.second
                    val lc = LazyClass.of(className) { Class.forName(className, false, classLoader) }
                    jar.getInputStream(entry).use { input ->
                        classes[className] = analyseReflexClass(lc, input, classFinder, saving)
                    }
                }
            // Gradle 将 NMSProxy 类封装为资源，仍需加入元数据扫描以支持 Awake、事件等注解。
            val proxyIndex = jar.getJarEntry("META-INF/taboolib/nms-proxy/index")
            if (proxyIndex != null) {
                val names = jar.getInputStream(proxyIndex).bufferedReader(Charsets.UTF_8).use { it.readLines() }
                names.filter { it.isNotBlank() }.forEach { rawName ->
                    val className = rawName.trim().replace('/', '.')
                    check(!classes.containsKey(className)) { "Duplicate NMSProxy class: $className" }
                    val entry = jar.getJarEntry("META-INF/taboolib/nms-proxy/${className.replace('.', '/')}.bin")
                        ?: error("Missing packaged NMSProxy class: $className")
                    val lc = LazyClass.of(className) { Class.forName(className, false, classLoader) }
                    jar.getInputStream(entry).use { input ->
                        classes[className] = analyseReflexClass(lc, input, classFinder, saving)
                    }
                }
            }
        }
        // 保存
        BinaryCache.save(cacheName, srcVersion) { ReflexClassMap.serializeToBytes(classes) }
    }
    // 是目录
    else {
        val classFinder = ClassAnalyser.ClassFinder { name -> Class.forName(name, false, classLoader) }
        srcFile.walk().filter { it.extension == "class" }.forEach {
            val className = it.path.substringAfter(srcFile.path).drop(1).replace('/', '.').replace('\\', '.').substringBeforeLast(".class")
            val lc = LazyClass.of(className) { Class.forName(className, false, classLoader) }
            it.inputStream().use { input ->
                classes[className] = analyseReflexClass(lc, input, classFinder, saving)
            }
        }
    }
    return classes
}

private fun analyseReflexClass(
    lc: LazyClass,
    input: java.io.InputStream,
    classFinder: ClassAnalyser.ClassFinder,
    saving: Boolean,
): ReflexClass {
    return if (!saving) {
        // 共享模式下 Reflex 位于 L1，必须使用插件 ClassLoader 作为 ClassFinder，
        // 避免 ASM 解析字段/父类/接口类型时退回 L1 的 Class.forName(name) 导致插件与隔离模块类 CNFE。
        ReflexClass(ClassAnalyser.analyseByASM(lc, input, classFinder), AnalyseMode.ASM_ONLY)
    } else {
        ReflexClass.of(lc, input, true)
    }
}

/**
 * 获取 URL 下的所有文件
 */
fun URL.getResources(): MutableMap<String, ByteArray> {
    val resources = ConcurrentHashMap<String, ByteArray>()
    val srcFile = toLocalFile()
    if (srcFile.isFile) {
        JarFile(srcFile).use { jar ->
            jar.stream().filter { !it.name.endsWith(".class") && !it.isDirectory }.forEach { entry ->
                jar.getInputStream(entry).use { input ->
                    resources[entry.name] = input.readBytes()
                }
            }
        }
    } else {
        srcFile.walk().filter { !it.isDirectory }.forEach {
            val relativePath = it.relativeTo(srcFile).path.replace('\\', '/')
            resources[relativePath] = it.readBytes()
        }
    }
    return resources
}

/**
 * 获取 URL 下的所有文件，资源内容在首次访问时读取
 *
 * @return 按需读取内容的资源视图
 */
internal fun URL.getResourceView(): Map<String, ByteArray> {
    val srcFile = toLocalFile()
    return ResourceMap.of {
        val providers = LinkedHashMap<String, () -> ByteArray>()
        if (srcFile.isFile) {
            JarFile(srcFile).use { jar ->
                jar.stream().filter { !it.name.endsWith(".class") && !it.isDirectory }.forEach {
                    val name = it.name
                    providers[name] = {
                        JarFile(srcFile).use { currentJar ->
                            currentJar.getInputStream(currentJar.getJarEntry(name)).use { input ->
                                input.readBytes()
                            }
                        }
                    }
                }
            }
        } else {
            srcFile.walk().filter { !it.isDirectory }.forEach {
                val relativePath = it.relativeTo(srcFile).path.replace('\\', '/')
                providers[relativePath] = { it.readBytes() }
            }
        }
        providers
    }
}

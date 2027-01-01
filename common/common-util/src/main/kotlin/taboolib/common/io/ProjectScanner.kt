package taboolib.common.io

import org.tabooproject.reflex.ReflexClass
import org.tabooproject.reflex.ReflexClassMap
import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.io.File
import java.net.URL
import java.util.LinkedList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

const val CLASS_INDEX_RESOURCE = TABOOLIB_INDEX_ENTRY

/** 获取指定插件上下文本体 JAR 的类映射（按 PluginContext 隔离并软引用缓存）。 */
fun getRunningClassMapInJar(ctx: PluginContext): Map<String, ReflexClass> {
    return PluginScanner.classMap(ctx)
}

/** 当前插件的所有类（在本体中，按当前 PluginContext 路由）。 */
inline val runningClassMapInJar: Map<String, ReflexClass>
    get() = PluginScanner.classMap(TabooLib.callerContext())

/** 获取指定插件上下文的类映射。 */
fun getRunningClassMap(ctx: PluginContext): Map<String, ReflexClass> {
    return PluginScanner.classMap(ctx)
}

/** 当前插件的所有类。 */
inline val runningClassMap: Map<String, ReflexClass>
    get() = PluginScanner.classMap(TabooLib.callerContext())

/** 获取指定插件上下文的所有类名（轻量只读键集，不触发全包 ASM 扫描与 BinaryCache 落盘）。 */
fun getRunningClassNames(ctx: PluginContext): Set<String> {
    return PluginScanner.classNames(ctx)
}

/** 当前插件的所有类名（轻量只读键集，不触发 ReflexClass 反序列化，适用于内部类前缀匹配等场景）。 */
inline val runningClassNames: Set<String>
    get() = PluginScanner.classNames(TabooLib.callerContext())

/** 获取指定插件上下文的类映射（排除第三方库）。 */
fun getRunningClassMapWithoutLibrary(ctx: PluginContext): Map<String, ReflexClass> {
    return PluginScanner.classMapWithoutLibrary(ctx)
}

/** 当前插件的所有类（排除第三方库）。 */
inline val runningClassMapWithoutLibrary: Map<String, ReflexClass>
    get() = PluginScanner.classMapWithoutLibrary(TabooLib.callerContext())

/** 获取指定插件上下文的所有类集合。 */
fun getRunningClasses(ctx: PluginContext): List<ReflexClass> {
    return LinkedList(PluginScanner.classMap(ctx).values)
}

/** 当前插件的所有类的集合。 */
inline val runningClasses: List<ReflexClass>
    get() = getRunningClasses(TabooLib.callerContext())

/** 获取指定插件上下文的所有类集合（排除第三方库）。 */
fun getRunningClassesWithoutLibrary(ctx: PluginContext): List<ReflexClass> {
    return LinkedList(PluginScanner.classMapWithoutLibrary(ctx).values)
}

/** 当前插件的所有类的集合（排除 TabooLib 第三方库）。 */
inline val runningClassesWithoutLibrary: List<ReflexClass>
    get() = getRunningClassesWithoutLibrary(TabooLib.callerContext())

/** 获取指定插件上下文的顶层类映射（排除匿名类、内部类）。 */
fun getRunningExactClassMap(ctx: PluginContext): Map<String, ReflexClass> {
    return PluginScanner.exactClassMap(ctx)
}

/** 当前插件的所有类（排除匿名类、内部类）。 */
inline val runningExactClassMap: Map<String, ReflexClass>
    get() = PluginScanner.exactClassMap(TabooLib.callerContext())

/** 获取指定插件上下文的顶层类集合（排除匿名类、内部类）。 */
fun getRunningExactClasses(ctx: PluginContext): List<ReflexClass> {
    return LinkedList(PluginScanner.exactClassMap(ctx).values)
}

/** 当前插件的所有类的集合（排除匿名类、内部类）。 */
inline val runningExactClasses: List<ReflexClass>
    get() = getRunningExactClasses(TabooLib.callerContext())

/** 获取指定插件上下文本体 JAR 的资源映射（按 PluginContext 隔离，按需读取）。 */
fun getRunningResourcesInJar(ctx: PluginContext): Map<String, ByteArray> {
    return PluginScanner.resources(ctx)
}

/** 获取指定插件上下文的全部资源映射。 */
fun getRunningResources(ctx: PluginContext): Map<String, ByteArray> {
    return PluginScanner.resources(ctx)
}

/** 当前插件的所有资源文件（在本体中）。 */
inline val runningResourcesInJar: Map<String, ByteArray>
    get() = PluginScanner.resources(TabooLib.callerContext())

/** 当前插件的所有资源文件。 */
inline val runningResources: Map<String, ByteArray>
    get() = PluginScanner.resources(TabooLib.callerContext())

/** 计算当前共享 CorePool 挂载 JAR 的轻量版本摘要，供 BinaryCache 联合失效校验。 */
fun sharedCoreJarsDigest(): String {
    return PluginScanner.sharedCoreJarsDigest()
}

/** 旧候选类 API 使用的共享模块索引类表。 */
fun getSharedCoreInjectClasses(): Map<String, ReflexClass> {
    return PluginClassIndex.sharedCoreClasses()
}

/** 兼容旧的候选类查询，同名类以插件本体为准。 */
fun scanClassCandidatesForContext(ctx: PluginContext): Map<String, ReflexClass> {
    return PluginClassIndex.sharedCoreClasses() + PluginScanner.classMap(ctx)
}

fun serializeCandidateClassMap(classes: Map<String, ReflexClass>): ByteArray {
    return ReflexClassMap.serializeToBytes(classes)
}

fun deserializeCandidateClassMap(bytes: ByteArray, loader: ClassLoader): Map<String, ReflexClass> {
    return ReflexClassMap.deserializeFromBytes(bytes) { name -> Class.forName(name, false, loader) }
}

/** 运行期动态加载的文件。 */
@Deprecated("6.5 共享核不再支持全局可变加载表，已无实质作用")
val extraLoadedFiles = CopyOnWriteArrayList<File>()

/** 运行期动态加载的类。 */
@Deprecated("6.5 共享核不再支持全局可变加载表，已无实质作用")
var extraLoadedClasses = ConcurrentHashMap<String, ReflexClass>()

/** 运行期动态加载的资源文件。 */
@Deprecated("6.5 共享核不再支持全局可变加载表，已无实质作用")
var extraLoadedResources = ConcurrentHashMap<String, ByteArray>()

internal fun URL.toLocalFile(): File {
    return PluginScanner.toLocalFile(this)
}

/** 获取 URL 下的所有类。 */
fun URL.getClasses(classLoader: ClassLoader = ScopedContext.currentOrNull()?.pluginClassLoader ?: TabooLib::class.java.classLoader): Map<String, ReflexClass> {
    return PluginScanner.scanClasses(this, classLoader, saving = false)
}

/** 获取 URL 下的所有类（可控制是否写入 Reflex 全局缓存）。 */
fun URL.getClasses(classLoader: ClassLoader, saving: Boolean): Map<String, ReflexClass> {
    return PluginScanner.scanClasses(this, classLoader, saving)
}

/** 获取 URL 下的所有文件。 */
fun URL.getResources(): MutableMap<String, ByteArray> {
    return PluginScanner.scanResources(this)
}

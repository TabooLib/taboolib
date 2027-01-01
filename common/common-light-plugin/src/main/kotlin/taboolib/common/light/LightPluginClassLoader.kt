package taboolib.common.light

import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.util.Collections
import java.util.Enumeration
import java.util.LinkedHashMap

/**
 * 轻插件隔离类加载器：
 * <ul>
 *   <li>类加载遵循 {@code parent -> self -> declared depends (DAG)}：
 *     <ol>
 *       <li>天然共享宿主插件公共 API、平台 API 与 TabooLib 共享 `CorePool`/`DepPool`；</li>
 *       <li>仅允许访问在平台描述文件（如 `plugin.yml`）的 `depend` / `softdepend` 中声明的上游轻插件类（支持多级传递与菱形依赖去重）；</li>
 *       <li>未声明依赖的兄弟轻插件之间物理不可见，配合级联热重载彻底杜绝跨模块陈旧类引用与类加载器泄漏。</li>
 *     </ol>
 *   </li>
 *   <li>资源加载遵循 child-first：优先读取本轻插件 JAR 内的 `config.yml`、`lang/` 等私有资源，避免与宿主同名资源冲突；
 *       `getResources` 合并子模块与父加载器资源并按 URL 去重，保证 `META-INF/services/` SPI 发现正常。</li>
 * </ul>
 */
class LightPluginClassLoader @JvmOverloads constructor(
    val pluginId: String,
    stagedJar: File,
    parent: ClassLoader,
    dependencyLoaders: List<LightPluginClassLoader> = emptyList(),
    private val nativeDependencyLoaders: List<ClassLoader> = emptyList(),
) : URLClassLoader(arrayOf(stagedJar.toURI().toURL()), parent) {

    // 前置插件已按拓扑顺序构造。保留原深度优先顺序，菱形依赖只访问一次。
    private val searchOrder: List<LightPluginClassLoader> = when (dependencyLoaders.size) {
        0 -> emptyList()
        1 -> dependencyLoaders.first().let { listOf(it) + it.searchOrder }
        else -> buildSet {
            for (dep in dependencyLoaders) {
                if (add(dep)) addAll(dep.searchOrder)
            }
        }.toList()
    }

    /** 仅预检类资源，不加载类或公开前置插件的普通资源。非 URL 加载器可能动态定义类，交由实际解析确认。 */
    fun canResolveClassResource(path: String): Boolean {
        if (!path.endsWith(".class")) return false
        if (findLightOwner(path) != null) return true
        if (parent !is URLClassLoader || hasParentResource(path)) return true
        for (loader in nativeDependencyLoaders) {
            if (loader !is URLClassLoader || loader.getResource(path) != null) return true
        }
        return false
    }

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        synchronized(getClassLoadingLock(name)) {
            findLoadedClass(name)?.let {
                if (resolve) resolveClass(it)
                return it
            }
            // 自有或上游轻插件拥有该字节码且父链不含同名类资源时直接本地定义，避免 Paper PluginClassLoader 跨插件遍历抛异常
            if (!name.startsWith("java.")) {
                val path = name.replace('.', '/') + ".class"
                val owner = findLightOwner(path)
                if (owner != null && !hasParentResource(path)) {
                    owner.findLocalClass(name)?.let {
                        if (resolve) resolveClass(it)
                        return it
                    }
                }
            }
            return super.loadClass(name, resolve)
        }
    }

    override fun findClass(name: String): Class<*> {
        return try {
            super.findClass(name)
        } catch (notInSelf: ClassNotFoundException) {
            for (dep in searchOrder) {
                dep.findLocalClass(name)?.let { return it }
            }
            for (nativeLoader in nativeDependencyLoaders) {
                try {
                    return nativeLoader.loadClass(name)
                } catch (_: ClassNotFoundException) {
                }
            }
            throw notInSelf
        }
    }

    /**
     * 仅在上游依赖轻插件 DAG 内按类查找（不重复回溯公共 parent），避免菱形依赖重复搜索。
     */
    private fun findLocalClass(name: String): Class<*>? {
        synchronized(getClassLoadingLock(name)) {
            findLoadedClass(name)?.let { return it }
            try {
                return super.findClass(name)
            } catch (_: ClassNotFoundException) {
            }
        }
        return null
    }

    private fun findLightOwner(path: String): LightPluginClassLoader? {
        if (findResource(path) != null) return this
        for (dep in searchOrder) {
            if (dep.findResource(path) != null) return dep
        }
        return null
    }

    // Paper PluginClassLoader.getResource 仅检索宿主 JAR 与 libraryLoader 而不委托 parent，需沿父链逐级探测
    private fun hasParentResource(path: String): Boolean {
        var cl: ClassLoader? = parent
        while (cl != null) {
            if (cl.getResource(path) != null) return true
            cl = cl.parent
        }
        return false
    }

    override fun getResource(name: String): URL? {
        return findResource(name) ?: parent?.getResource(name)
    }

    override fun getResources(name: String): Enumeration<URL> {
        val merged = LinkedHashMap<String, URL>()
        val local = findResources(name)
        while (local.hasMoreElements()) {
            val url = local.nextElement()
            merged.putIfAbsent(url.toExternalForm(), url)
        }
        val parentLoader = parent
        if (parentLoader != null) {
            val inherited = parentLoader.getResources(name)
            while (inherited.hasMoreElements()) {
                val url = inherited.nextElement()
                merged.putIfAbsent(url.toExternalForm(), url)
            }
        }
        return Collections.enumeration(merged.values)
    }

    override fun toString(): String {
        return "LightPluginClassLoader(id=$pluginId)"
    }

    companion object {
        init {
            registerAsParallelCapable()
        }
    }
}

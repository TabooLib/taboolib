package taboolib.common.light

import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.util.Collections
import java.util.Enumeration
import java.util.IdentityHashMap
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
    private val dependencyLoaders: List<LightPluginClassLoader> = emptyList(),
    private val nativeDependencyLoaders: List<ClassLoader> = emptyList(),
) : URLClassLoader(arrayOf(stagedJar.toURI().toURL()), parent) {

    override fun findClass(name: String): Class<*> {
        return try {
            super.findClass(name)
        } catch (notInSelf: ClassNotFoundException) {
            if (dependencyLoaders.isNotEmpty()) {
                val visited = Collections.newSetFromMap(IdentityHashMap<LightPluginClassLoader, Boolean>())
                visited.add(this)
                for (dep in dependencyLoaders) {
                    val found = dep.findInDependencyGraph(name, visited)
                    if (found != null) {
                        return found
                    }
                }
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
    private fun findInDependencyGraph(name: String, visited: MutableSet<LightPluginClassLoader>): Class<*>? {
        if (!visited.add(this)) {
            return null
        }
        synchronized(getClassLoadingLock(name)) {
            findLoadedClass(name)?.let { return it }
            try {
                return super.findClass(name)
            } catch (_: ClassNotFoundException) {
            }
        }
        for (dep in dependencyLoaders) {
            val found = dep.findInDependencyGraph(name, visited)
            if (found != null) {
                return found
            }
        }
        return null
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

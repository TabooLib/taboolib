package taboolib.common.io

import org.tabooproject.reflex.ClassAnalyser
import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 绑定在指定 [PluginContext] 上的带负缓存 [ClassAnalyser.ClassFinder]：
 * 同上下文内多次解析不存在的软依赖类（如未安装插件的事件类）时，避免反复穿透服务端插件类加载器组并构造大量堆栈追踪。
 */
object PluginClassFinder {

    val CONTEXT_KEY = ContextKey.of<ConcurrentHashMap<String, Any>>("ProjectIndex.pluginClassLookup")
    val MISSING_SENTINEL = Any()

    class CachedClassNotFoundException(name: String) : ClassNotFoundException(name) {
        override fun fillInStackTrace(): Throwable = this
    }

    fun of(ctx: PluginContext): ClassAnalyser.ClassFinder {
        val loader = ctx.pluginClassLoader ?: TabooLib::class.java.classLoader
        val lookup = ctx.getOrPut(CONTEXT_KEY) { ConcurrentHashMap() }
        return ClassAnalyser.ClassFinder { name ->
            val cached = lookup[name]
            if (cached != null) {
                if (cached === MISSING_SENTINEL) {
                    throw CachedClassNotFoundException(name)
                }
                return@ClassFinder cached as Class<*>
            }
            try {
                val loaded = Class.forName(name, false, loader)
                lookup.putIfAbsent(name, loaded)
                loaded
            } catch (ex: ClassNotFoundException) {
                lookup.putIfAbsent(name, MISSING_SENTINEL)
                throw ex
            }
        }
    }

    fun clear(ctx: PluginContext) {
        ctx.remove(CONTEXT_KEY)
    }
}

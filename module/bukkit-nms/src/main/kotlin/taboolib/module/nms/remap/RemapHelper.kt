package taboolib.module.nms.remap

import org.objectweb.asm.Type
import taboolib.common.TabooLib
import taboolib.common.reflect.ClassHelper
import taboolib.common.runtime.ContextKey
import java.util.concurrent.ConcurrentHashMap

/**
 * TabooLib
 * taboolib.module.nms.remap.RemapHelper
 *
 * @author 坏黑
 * @since 2024/7/21 23:23
 */
object RemapHelper {

    private val descriptorTypeCacheMap = ConcurrentHashMap<String, Array<Class<*>>>()
    private val PLUGIN_DESCRIPTOR_CACHE_KEY = ContextKey.of<ConcurrentHashMap<String, Array<Class<*>>>>("RemapHelper.descriptorTypes")
    // TabooLib 最低运行时已是 Java 8，固定开启自动装箱以避开旧 Commons Lang 无法识别新 Java 的问题。
    private const val autoboxing = true

    /**
     * 根据「方法描述符」中的「参数」检查与目标「方法描述符」中的「参数」是否匹配
     *
     * @param check 方法描述符（例如：(Ljava/lang/String;I)V）
     * @param to 目标方法描述符（例如：(Ljava/lang/String;I)V）
     */
    fun checkParameterType(check: String, to: String): Boolean {
        return ClassHelper.isAssignable(getParameterTypes(check), getParameterTypes(to), autoboxing)
    }

    /**
     * 根据「方法描述符」中的「返回值」检查与目标「方法描述符」中的「返回值」是否匹配
     *
     * @param check 方法描述符（例如：(Ljava/lang/String;I)V）
     * @param to 目标方法描述符（例如：(Ljava/lang/String;I)V）
     */
    fun checkReturnType(check: String, to: String): Boolean {
        val ctx = TabooLib.contextOfOrNull(RemapHelper::class.java)
        return ClassHelper.getClass(Type.getReturnType(check).className, false, ctx) == ClassHelper.getClass(Type.getReturnType(to).className, false, ctx)
    }

    /**
     * 根据「参数实例」检查与目标「方法描述符」是否匹配
     *
     * @param check 参数实例（例如："字符串", 1）
     * @param to 目标方法描述符（例如：(Ljava/lang/String;I)V）
     */
    fun checkParameterType(check: Array<Any?>, to: String): Boolean {
        // 不再使用 Reflex 的判断方式
        // 相比 Reflex 的 Reflection.isAssignableFrom，此方法是反向的：
        // 左侧（cls）为检查类（想要分配的类）
        // 右侧（toClass）为目标类
        // 因此，如果 cls 可以分配给 toClass，则返回 true
        return ClassHelper.isAssignable(check.map { p -> p?.javaClass }.toTypedArray(), getParameterTypes(to), autoboxing)
    }

    /**
     * 获取方法描述符中的参数类型
     */
    fun getParameterTypes(descriptor: String): Array<Class<*>> {
        descriptorTypeCacheMap[descriptor]?.let { return it }
        val ctx = TabooLib.contextOfOrNull(RemapHelper::class.java)
        val pluginCache = ctx?.get(PLUGIN_DESCRIPTOR_CACHE_KEY)
        pluginCache?.get(descriptor)?.let { return it }

        val classes = Type.getType(descriptor).argumentTypes.map { ClassHelper.getClass(it.className, false, ctx) }.toTypedArray()
        if (classes.all { isSharedClassLoader(it.classLoader) }) {
            descriptorTypeCacheMap[descriptor] = classes
        } else if (ctx != null && !ctx.isClosed) {
            ctx.getOrPut(PLUGIN_DESCRIPTOR_CACHE_KEY) { ConcurrentHashMap() }[descriptor] = classes
        }
        return classes
    }

    private fun isSharedClassLoader(loader: ClassLoader?): Boolean {
        if (loader == null) return true
        val kernelLoader = RemapHelper::class.java.classLoader
        if (loader === kernelLoader) return true
        var parent = kernelLoader?.parent
        while (parent != null) {
            if (loader === parent) return true
            parent = parent.parent
        }
        return try {
            val bukkitLoader = Class.forName("org.bukkit.Bukkit", false, kernelLoader).classLoader
            loader === bukkitLoader
        } catch (_: Throwable) {
            false
        }
    }
}

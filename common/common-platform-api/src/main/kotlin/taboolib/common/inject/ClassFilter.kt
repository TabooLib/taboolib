package taboolib.common.inject

import org.tabooproject.reflex.ClassAnnotation
import org.tabooproject.reflex.ReflexClass
import taboolib.common.Requires
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.runtime.PluginContext

/** 类级准入条件求值器（`@PlatformSide`、`@Requires`）。 */
internal object ClassFilter {

    fun accepts(cls: ReflexClass, ctx: PluginContext? = null): Boolean {
        return checkPlatform(cls) && checkRequires(cls, ctx)
    }

    fun checkPlatform(cls: ReflexClass): Boolean {
        if (!cls.structure.isAnnotationPresent(PlatformSide::class.java)) return true
        val value = cls.structure.getAnnotation(PlatformSide::class.java).enumNameList("value")
        return value.isEmpty() || Platform.CURRENT.name in value
    }

    fun checkRequires(cls: ReflexClass, ctx: PluginContext? = null): Boolean {
        if (!cls.structure.isAnnotationPresent(Requires::class.java)) return true
        return checkSingleRequires(cls.structure.getAnnotation(Requires::class.java), ctx)
    }

    private fun checkSingleRequires(annotation: ClassAnnotation, ctx: PluginContext?): Boolean {
        if (annotation.list<String>("classes").any { !isClassPresent(it.removePrefix("!"), ctx) }) return false
        if (annotation.list<String>("missingClasses").any { isClassPresent(it.removePrefix("!"), ctx) }) return false
        if (annotation.list<String>("systemProperty").any { !checkSystemProperty(it) }) return false
        if (annotation.list<String>("env").any { !checkEnvironmentVariable(it) }) return false
        return true
    }

    fun isClassPresent(className: String, ctx: PluginContext? = null): Boolean {
        return try {
            val cl = ctx?.pluginClassLoader ?: ClassFilter::class.java.classLoader
            Class.forName(className, false, cl)
            true
        } catch (_: ClassNotFoundException) {
            false
        }
    }

    /** 检查系统属性条件（格式: `key=value`、`key!=value` 或 `key`）。 */
    fun checkSystemProperty(condition: String): Boolean {
        return checkKeyCondition(condition, "系统属性", System::getProperty)
    }

    /** 检查环境变量条件（格式: `KEY=value`、`KEY!=value` 或 `KEY`）。 */
    fun checkEnvironmentVariable(condition: String): Boolean {
        return checkKeyCondition(condition, "环境变量", System::getenv)
    }

    private fun checkKeyCondition(condition: String, label: String, lookup: (String) -> String?): Boolean {
        val neqIdx = condition.indexOf("!=")
        if (neqIdx != -1) {
            val key = condition.substring(0, neqIdx)
            require(key.isNotEmpty()) { "${label}条件格式错误: key 不能为空" }
            return condition.substring(neqIdx + 2) != lookup(key)
        }
        val eqIdx = condition.indexOf('=')
        if (eqIdx == -1) {
            return lookup(condition) != null
        }
        val key = condition.substring(0, eqIdx)
        require(key.isNotEmpty()) { "${label}条件格式错误: key 不能为空" }
        return condition.substring(eqIdx + 1) == lookup(key)
    }
}

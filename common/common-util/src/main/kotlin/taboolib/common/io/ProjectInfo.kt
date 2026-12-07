package taboolib.common.io

import taboolib.boot.Environment
import taboolib.common.runtime.ScopedContext

/**
 * 是否为开发模式
 */
val isDebugMode: Boolean
    get() = Environment.isDebugMode()

/**
 * 是否为开发模式
 */
val isDevelopmentMode: Boolean
    get() = Environment.isDevMode()

/**
 * taboolib 字符串
 */
val taboolibId: String
    get() = charArrayOf('t', 'a', 'b', 'o', 'o', 'l', 'i', 'b').concatToString()

/**
 * 组名（项目标识）
 * 例如：org.tabooproject
 */
val groupId = "taboolib".substringBefore(".$taboolibId")
    get() {
        if (field == "taboolib") return System.getProperty("taboolib.group", field)
        return field
    }

/**
 * taboolib 路径
 * 例如：org.tabooproject.taboolib
 */
val taboolibPath: String
    get() = if (groupId == taboolibId) taboolibId else "$groupId.$taboolibId"

/**
 * 特定类的组名
 * 传入：org.tabooproject.taboolib.platform.BukkitPlugin
 * 传出：org.tabooproject
 */
val Class<*>.groupId: String
    get() {
        val dotToken = ".$taboolibId"
        return when {
            name.contains(dotToken) -> name.substringBefore(dotToken)
            name.startsWith("$taboolibId.") || name == taboolibId -> taboolibId
            else -> ScopedContext.currentOrNull()?.pluginPackage ?: name.substringBeforeLast('.', "")
        }
    }

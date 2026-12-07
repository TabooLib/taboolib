package taboolib.common.platform.function

import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.service.PlatformAdapter
import taboolib.common.runtime.PluginContext
import taboolib.common.util.Location
import java.util.*

inline val adapterService: PlatformAdapter
    get() = PlatformFactory.adapter()

fun getAdapterService(ctx: PluginContext): PlatformAdapter {
    return PlatformFactory.adapter(ctx)
}

/**
 * 获取控制台
 */
@Suppress("NOTHING_TO_INLINE")
inline fun console(): ProxyCommandSender {
    return adapterService.console()
}

/**
 * 将平台实现转换为跨平台实现
 */
@Suppress("NOTHING_TO_INLINE")
inline fun adaptCommandSender(any: Any): ProxyCommandSender {
    return adapterService.adaptCommandSender(any)
}

/**
 * 获取所有在线玩家
 */
@Suppress("NOTHING_TO_INLINE")
inline fun onlinePlayers(): List<ProxyPlayer> {
    return adapterService.onlinePlayers()
}

/**
 * 将平台实现转换为跨平台实现
 */
@Suppress("NOTHING_TO_INLINE")
inline fun adaptPlayer(any: Any): ProxyPlayer {
    return adapterService.adaptPlayer(any)
}

/**
 * 通过名称获取玩家
 */
@Suppress("NOTHING_TO_INLINE")
inline fun getProxyPlayer(name: String): ProxyPlayer? {
    return onlinePlayers().firstOrNull { it.name.equals(name, true) }
}

/**
 * 通过 UUID 获取玩家
 */
@Suppress("NOTHING_TO_INLINE")
inline fun getProxyPlayer(uuid: UUID): ProxyPlayer? {
    return onlinePlayers().firstOrNull { it.uniqueId == uuid }
}

/**
 * 将平台实现转换为跨平台实现
 */
@Suppress("NOTHING_TO_INLINE")
inline fun adaptLocation(any: Any): Location {
    return adapterService.adaptLocation(any)
}

/**
 * 将跨平台实现转换为平台实现
 */
@Suppress("UNCHECKED_CAST", "NOTHING_TO_INLINE")
inline fun <T> platformLocation(location: Location): T {
    return adapterService.platformLocation(location) as T
}

/**
 * 获取所有世界
 */
@Suppress("NOTHING_TO_INLINE")
inline fun allWorlds(): List<String> {
    return adapterService.allWorlds()
}

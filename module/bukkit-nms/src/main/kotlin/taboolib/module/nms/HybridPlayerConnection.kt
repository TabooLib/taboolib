package taboolib.module.nms

import java.lang.reflect.Modifier

/** CatServer 的 b 在 1.18.2 是玩家连接，在 1.20.1 却是静态 LOGGER。字段名只决定优先级。 */
internal fun findHybridPlayerConnection(player: Any, universal: Boolean): Any? {
    val names = if (universal) {
        listOf("connection", "b", "c", "playerConnection")
    } else {
        listOf("playerConnection", "b", "c", "connection")
    }
    for (owner in generateSequence<Class<*>>(player.javaClass) { it.superclass }) {
        val candidates = owner.declaredFields.filter { !Modifier.isStatic(it.modifiers) && it.type.isPlayerConnection() }
        val ordered = candidates.sortedBy { field -> names.indexOf(field.name).takeIf { it >= 0 } ?: names.size }
        for (field in ordered) {
            try {
                field.isAccessible = true
                field.get(player)?.let { return it }
            } catch (_: IllegalAccessException) {
                continue
            }
        }
    }
    return null
}

// 兼容 Spigot、Mojang 和旧版 Forge 映射及其子类，避免通过 Class.forName 触发混合端重映射。
private fun Class<*>.isPlayerConnection(): Boolean {
    return generateSequence(this) { it.superclass }.any {
        when (it.simpleName) {
            "PlayerConnection", "ServerGamePacketListenerImpl", "NetHandlerPlayServer", "ServerPlayNetHandler" -> true
            else -> false
        }
    }
}

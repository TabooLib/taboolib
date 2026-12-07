package taboolib.expansion

import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide

@PlatformSide(Platform.BUKKIT)
object MultipleHandlerListener {

    private val HOOKS_KEY = taboolib.common.runtime.ContextKey.of<java.util.concurrent.CopyOnWriteArrayList<MultipleHandler>>("MultipleHandlerListener.hooks")

    val hooks: MutableList<MultipleHandler>
        get() = taboolib.common.TabooLib.activeContext().getOrPut(HOOKS_KEY) { java.util.concurrent.CopyOnWriteArrayList() }

    @SubscribeEvent
    fun onPlayerJoin(event: PlayerJoinEvent) {
        hooks.forEach {
            it.setupDataContainer(event.player.uniqueId.toString())
        }
    }

    @SubscribeEvent
    fun onPlayerQuit(event: PlayerQuitEvent) {
        hooks.forEach {
            it.removeDataContainer(event.player.uniqueId.toString())
        }
    }
}

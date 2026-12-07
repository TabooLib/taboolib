package taboolib.platform

import com.velocitypowered.api.command.CommandSource
import com.velocitypowered.api.proxy.Player
import taboolib.common.TabooLib
import taboolib.common.platform.*
import taboolib.common.platform.service.PlatformAdapter
import taboolib.common.util.Location
import taboolib.platform.type.VelocityCommandSender
import taboolib.platform.type.VelocityPlayer

/**
 * TabooLib
 * taboolib.platform.VelocityAdapter
 */
class VelocityAdapter : PlatformAdapter {

    override fun console(): ProxyCommandSender {
        return adaptCommandSender(VelocityRuntime.proxyServer(TabooLib.activeContextOrNull()).consoleCommandSource)
    }

    override fun onlinePlayers(): List<ProxyPlayer> {
        return VelocityRuntime.proxyServer(TabooLib.activeContextOrNull()).allPlayers.map { adaptPlayer(it) }
    }

    override fun adaptPlayer(any: Any): ProxyPlayer {
        return VelocityPlayer(any as Player, VelocityRuntime.proxyServer(TabooLib.activeContextOrNull()))
    }

    override fun adaptCommandSender(any: Any): ProxyCommandSender {
        val server = VelocityRuntime.proxyServer(TabooLib.activeContextOrNull())
        return if (any is Player) VelocityPlayer(any, server) else VelocityCommandSender(any as CommandSource, server)
    }

    override fun adaptLocation(any: Any): Location {
        error("Unsupported")
    }

    override fun platformLocation(location: Location): Any {
        error("Unsupported")
    }

    override fun allWorlds(): List<String> {
        error("Unsupported")
    }

    companion object {

        @JvmField
        val INSTANCE = VelocityAdapter()
    }
}

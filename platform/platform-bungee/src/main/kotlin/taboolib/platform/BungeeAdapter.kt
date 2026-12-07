package taboolib.platform

import net.md_5.bungee.api.CommandSender
import net.md_5.bungee.api.connection.ProxiedPlayer
import net.md_5.bungee.api.plugin.Plugin
import taboolib.common.TabooLib
import taboolib.common.platform.*
import taboolib.common.platform.service.PlatformAdapter
import taboolib.common.util.Location
import taboolib.platform.type.BungeeCommandSender
import taboolib.platform.type.BungeePlayer

/**
 * TabooLib
 * taboolib.platform.BungeeAdapter
 */
class BungeeAdapter : PlatformAdapter {

    val plugin: Plugin
        get() = BungeeRuntime.nativePlugin(TabooLib.activeContext())

    override fun console(): ProxyCommandSender {
        return adaptCommandSender(BungeeRuntime.proxyServer(TabooLib.activeContextOrNull()).console)
    }

    override fun onlinePlayers(): List<ProxyPlayer> {
        return BungeeRuntime.proxyServer(TabooLib.activeContextOrNull()).players.map { adaptPlayer(it) }
    }

    override fun adaptPlayer(any: Any): ProxyPlayer {
        return BungeePlayer(any as ProxiedPlayer)
    }

    override fun adaptCommandSender(any: Any): ProxyCommandSender {
        return if (any is ProxiedPlayer) adaptPlayer(any) else BungeeCommandSender(any as CommandSender)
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
        val INSTANCE = BungeeAdapter()
    }
}

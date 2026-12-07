package taboolib.platform

import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import taboolib.common.TabooLib
import taboolib.common.platform.*
import taboolib.common.platform.service.PlatformAdapter
import taboolib.common.util.Location
import taboolib.platform.type.BukkitCommandSender
import taboolib.platform.type.BukkitPlayer

/**
 * TabooLib
 * taboolib.platform.BukkitAdapter
 *
 * @author sky
 * @since 2021/6/17 12:22 上午
 */
class BukkitAdapter : PlatformAdapter {

    val nativePlugin: Plugin
        get() = BukkitPlatform.getNativePlugin(TabooLib.activeContext())

    val plugin: Plugin
        get() = BukkitPlatform.getNativePlugin(TabooLib.activeContext())

    override fun console(): ProxyCommandSender {
        return adaptCommandSender(Bukkit.getConsoleSender())
    }

    override fun onlinePlayers(): List<ProxyPlayer> {
        return try {
            Bukkit.getOnlinePlayers().map { adaptPlayer(it) }
        } catch (_: NoSuchMethodError) {
            Bukkit.getWorlds().flatMap { it.players }.filter { Bukkit.getPlayer(it.uniqueId) != null }.map { adaptPlayer(it) }
        }
    }

    override fun adaptPlayer(any: Any): ProxyPlayer {
        return BukkitPlayer(any as Player)
    }

    override fun adaptCommandSender(any: Any): ProxyCommandSender {
        return if (any is Player) adaptPlayer(any) else BukkitCommandSender(any as CommandSender)
    }

    override fun adaptLocation(any: Any): Location {
        return (any as org.bukkit.Location).toProxyLocation()
    }

    override fun platformLocation(location: Location): Any {
        return location.toBukkitLocation()
    }

    override fun allWorlds(): List<String> {
        return Bukkit.getWorlds().map { it.name }
    }

    fun Location.toBukkitLocation(): org.bukkit.Location {
        return org.bukkit.Location(world?.let { Bukkit.getWorld(it) }, x, y, z, yaw, pitch)
    }

    fun org.bukkit.Location.toProxyLocation(): Location {
        return Location(world?.name, x, y, z, yaw, pitch)
    }

    companion object {

        @JvmField
        val INSTANCE = BukkitAdapter()
    }
}

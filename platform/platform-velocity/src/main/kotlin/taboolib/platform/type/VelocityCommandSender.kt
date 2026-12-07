package taboolib.platform.type

import com.velocitypowered.api.command.CommandSource
import com.velocitypowered.api.proxy.ProxyServer
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import taboolib.common.platform.ProxyCommandSender
import taboolib.platform.VelocityRuntime

/**
 * TabooLib
 * taboolib.platform.type.VelocityCommandSender
 */
class VelocityCommandSender @JvmOverloads constructor(
    val sender: CommandSource,
    private val proxyServer: ProxyServer? = null,
) : ProxyCommandSender {

    override val origin: Any
        get() = sender

    override val name: String
        get() = "console"

    override var isOp: Boolean
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override fun isOnline(): Boolean {
        return true
    }

    override fun sendMessage(message: String) {
        sender.sendMessage(LegacyComponentSerializer.legacySection().deserialize(message))
    }

    override fun performCommand(command: String): Boolean {
        (proxyServer ?: VelocityRuntime.proxyServer()).commandManager.executeAsync(sender, command)
        return true
    }

    override fun hasPermission(permission: String): Boolean {
        return sender.hasPermission(permission)
    }
}

package taboolib.platform

import net.md_5.bungee.api.ChatColor
import net.md_5.bungee.api.CommandSender
import net.md_5.bungee.api.chat.BaseComponent
import net.md_5.bungee.api.chat.TextComponent
import net.md_5.bungee.api.chat.TranslatableComponent
import net.md_5.bungee.api.plugin.Command
import net.md_5.bungee.api.plugin.Plugin
import net.md_5.bungee.api.plugin.TabExecutor
import taboolib.common.TabooLib
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.CommandCompleter
import taboolib.common.platform.command.CommandExecutor
import taboolib.common.platform.command.CommandStructure
import taboolib.common.platform.command.component.CommandBase
import taboolib.common.platform.function.getAdapterService
import taboolib.common.platform.service.PlatformCommand
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.util.concurrent.CopyOnWriteArrayList

/**
 * TabooLib
 * taboolib.platform.BungeeCommand
 */
class BungeeCommand(private val context: PluginContext) : PlatformCommand, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val stateLock = Any()
    private val registeredCommands = CopyOnWriteArrayList<Command>()

    @Volatile
    private var closed = false

    init {
        context.registerCloseableOnce(BungeeCommand::class.java, this)
    }

    val plugin: Plugin
        get() = BungeeRuntime.nativePlugin(context)

    override fun registerCommand(
        command: CommandStructure,
        executor: CommandExecutor,
        completer: CommandCompleter,
        commandBuilder: CommandBase.() -> Unit,
    ) {
        val ctx = context
        synchronized(stateLock) {
            if (closed || ctx.isClosed) {
                return
            }
        }
        val owner = BungeeRuntime.nativePlugin(ctx)
        val proxy = BungeeRuntime.proxyServer(ctx)
        val permission = command.permission.ifEmpty { "${ctx.pluginId.lowercase()}.command.${command.name}.use" }
        val bungeeCmd = object : Command(command.name, permission, *command.aliases.toTypedArray()), TabExecutor {

            override fun execute(sender: CommandSender, args: Array<String>) {
                if (closed || ctx.isClosed) return
                ScopedContext.runWith(ctx) {
                    executor.execute(getAdapterService(ctx).adaptCommandSender(sender), command, command.name, args)
                }
            }

            override fun onTabComplete(sender: CommandSender, args: Array<String>): MutableIterable<String> {
                if (closed || ctx.isClosed) return ArrayList()
                return ScopedContext.callWith(ctx) {
                    completer.execute(getAdapterService(ctx).adaptCommandSender(sender), command, command.name, args)?.toMutableList() ?: ArrayList()
                }
            }
        }
        proxy.pluginManager.registerCommand(owner, bungeeCmd)
        var rollback = false
        synchronized(stateLock) {
            if (closed || ctx.isClosed) {
                rollback = true
            } else {
                registeredCommands.add(bungeeCmd)
            }
        }
        if (rollback) {
            runCatching { proxy.pluginManager.unregisterCommand(bungeeCmd) }
        }
    }

    override fun unregisterCommand(command: String) {
        val matched = ArrayList<Command>()
        synchronized(stateLock) {
            for (cmd in registeredCommands) {
                if (cmd.name.equals(command, ignoreCase = true) || cmd.aliases.any { it.equals(command, ignoreCase = true) }) {
                    matched.add(cmd)
                }
            }
            registeredCommands.removeAll(matched.toSet())
        }
        if (matched.isEmpty()) {
            return
        }
        val pm = BungeeRuntime.proxyServer(context).pluginManager
        for (cmd in matched) {
            runCatching { pm.unregisterCommand(cmd) }
        }
    }

    override fun unregisterCommands() {
        val snapshot: List<Command>
        synchronized(stateLock) {
            snapshot = ArrayList(registeredCommands)
            registeredCommands.clear()
        }
        if (snapshot.isEmpty()) return
        val pm = BungeeRuntime.proxyServer(context).pluginManager
        for (cmd in snapshot) {
            runCatching { pm.unregisterCommand(cmd) }
        }
    }

    override fun close() {
        val snapshot: List<Command>
        synchronized(stateLock) {
            if (closed) return
            closed = true
            snapshot = ArrayList(registeredCommands)
            registeredCommands.clear()
        }
        if (snapshot.isEmpty()) return
        runCatching {
            val pm = BungeeRuntime.proxyServer(context).pluginManager
            for (cmd in snapshot) {
                runCatching { pm.unregisterCommand(cmd) }
            }
        }
    }

    override fun unknownCommand(sender: ProxyCommandSender, command: String, state: Int) {
        when (state) {
            1 -> sender.cast<CommandSender>().sendMessage(TranslatableComponent("command.unknown.command").also {
                it.color = ChatColor.RED
            })
            2 -> sender.cast<CommandSender>().sendMessage(TranslatableComponent("command.unknown.argument").also {
                it.color = ChatColor.RED
            })
            else -> return
        }
        val components = ArrayList<BaseComponent>()
        components += TextComponent(command)
        components += TranslatableComponent("command.context.here").also {
            it.color = ChatColor.RED
            it.isItalic = true
        }
        sender.cast<CommandSender>().sendMessage(*components.toTypedArray())
    }
}

package taboolib.platform

import net.afyer.afybroker.server.plugin.Command
import net.afyer.afybroker.server.plugin.Plugin
import net.afyer.afybroker.server.plugin.TabExecutor
import taboolib.common.TabooLib
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.CommandCompleter
import taboolib.common.platform.command.CommandExecutor
import taboolib.common.platform.command.CommandStructure
import taboolib.common.platform.command.component.CommandBase
import taboolib.common.platform.function.getAdapterService
import taboolib.common.platform.function.warning
import taboolib.common.platform.service.PlatformCommand
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.t
import taboolib.platform.type.AfyBrokerCommandSender
import java.util.concurrent.CopyOnWriteArrayList

/**
 * TabooLib
 * taboolib.platform.AfyBrokerCommand
 *
 * @author Ling556
 * @since 2024/5/09 23:51
 */
class AfyBrokerCommand(private val context: PluginContext) : PlatformCommand, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val stateLock = Any()
    private val registeredCommands = CopyOnWriteArrayList<Command>()

    @Volatile
    private var closed = false

    init {
        context.registerCloseableOnce(AfyBrokerCommand::class.java, this)
    }

    val plugin: Plugin
        get() = AfyBrokerRuntime.nativePlugin(context)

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
        val owner = AfyBrokerRuntime.nativePlugin(ctx)
        val pm = AfyBrokerRuntime.brokerServer(ctx).pluginManager
        val brokerCmd = object : Command(command.name, *command.aliases.toTypedArray()), TabExecutor {

            override fun execute(args: Array<String>) {
                if (closed || ctx.isClosed) return
                ScopedContext.runWith(ctx) {
                    executor.execute(getAdapterService(ctx).adaptCommandSender(AfyBrokerCommandSender), command, command.name, args)
                }
            }

            override fun onTabComplete(args: Array<String>): MutableIterable<String> {
                if (closed || ctx.isClosed) return ArrayList()
                return ScopedContext.callWith(ctx) {
                    completer.execute(getAdapterService(ctx).adaptCommandSender(AfyBrokerCommandSender), command, command.name, args)?.toMutableList() ?: ArrayList()
                }
            }
        }
        pm.registerCommand(owner, brokerCmd)
        var rollback = false
        synchronized(stateLock) {
            if (closed || ctx.isClosed) {
                rollback = true
            } else {
                registeredCommands.add(brokerCmd)
            }
        }
        if (rollback) {
            runCatching { pm.unregisterCommand(brokerCmd) }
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
        val pm = AfyBrokerRuntime.brokerServer(context).pluginManager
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
        val pm = AfyBrokerRuntime.brokerServer(context).pluginManager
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
            val pm = AfyBrokerRuntime.brokerServer(context).pluginManager
            for (cmd in snapshot) {
                runCatching { pm.unregisterCommand(cmd) }
            }
        }
    }

    override fun unknownCommand(sender: ProxyCommandSender, command: String, state: Int) {
        when (state) {
            1 -> warning(
                """
                    命令未找到。
                    Command not found.
                """.t()
            )
            2 -> warning(
                """
                    未知或不完整的命令。
                    Unknown or incomplete command.
                """.t()
            )
            else -> return
        }
    }
}

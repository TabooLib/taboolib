package taboolib.platform

import taboolib.common.TabooLib
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.CommandCompleter
import taboolib.common.platform.command.CommandExecutor
import taboolib.common.platform.command.CommandStructure
import taboolib.common.platform.command.component.CommandBase
import taboolib.common.platform.function.info
import taboolib.common.platform.service.PlatformCommand
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.runtime.kernel.KernelHooks
import java.util.concurrent.CopyOnWriteArraySet

/**
 * @author Score2
 * @since 2022/06/07 23:43
 */
class AppCommand(private val context: PluginContext) : PlatformCommand, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val stateLock = Any()
    private val ownedCommands = CopyOnWriteArraySet<Command>()

    @Volatile
    private var closed = false

    init {
        context.registerCloseableOnce(AppCommand::class.java, this)
    }

    companion object {

        val unknownCommandMessage: String
            get() = System.getProperty("taboolib.application.command.unknown.message") ?: "Unknown command."

        val commands: MutableSet<Command> = CopyOnWriteArraySet()

        fun register(command: Command) {
            commands.add(command)
        }

        fun unregister(name: String) {
            val matched = commands.filter { it.aliases.any { alias -> alias.equals(name, ignoreCase = true) } }
            matched.forEach { commands.remove(it) }
        }

        fun unregister(command: Command) {
            commands.remove(command)
        }

        fun runCommand(content: String) {
            if (content.isBlank()) {
                return
            }
            val label = if (content.contains(" ")) content.substringBefore(" ") else content
            val command = commands.find { it.aliases.any { alias -> alias.equals(label, ignoreCase = true) } }
            if (command == null) {
                val hostCtx = TabooLib.activeContextOrNull() ?: KernelHooks.getCurrentHost()?.takeIf { !it.isClosed }
                if (hostCtx != null) {
                    ScopedContext.runWith(hostCtx) {
                        info(unknownCommandMessage)
                    }
                } else {
                    println(unknownCommandMessage)
                }
                return
            }
            val args = if (content.contains(" ")) content.substringAfter(" ").split(" ") else listOf()
            val ctx = command.ownerContext
            if (ctx != null && !ctx.isClosed) {
                ScopedContext.runWith(ctx) {
                    command.executor.execute(AppConsole, command.command, label, args.toTypedArray())
                }
            }
        }

        fun suggest(content: String): List<String> {
            fun suggestion(): List<String> {
                return commands.flatMap { it.aliases }
            }
            if (content.isBlank()) {
                return suggestion()
            }
            val label = if (content.contains(" ")) content.substringBefore(" ") else content
            val command = commands.find { it.aliases.any { alias -> alias.equals(label, ignoreCase = true) } }
                ?: return suggestion().filter { it.startsWith(label, ignoreCase = true) }
            return if (content.contains(" ")) {
                val args = content.substringAfter(" ").split(" ").toTypedArray()
                val ctx = command.ownerContext
                if (ctx != null && !ctx.isClosed) {
                    ScopedContext.callWith(ctx) {
                        command.completer.execute(AppConsole, command.command, label, args) ?: listOf()
                    }
                } else {
                    listOf()
                }
            } else {
                listOf()
            }
        }
    }


    data class Command(
        val command: CommandStructure,
        val executor: CommandExecutor,
        val completer: CommandCompleter,
        val commandBuilder: CommandBase.() -> Unit,
    ) {
        @Volatile
        internal var ownerContext: PluginContext? = null

        val aliases get() = listOf(command.name, *command.aliases.toTypedArray())

        fun register() {
            register(this)
        }

        fun unregister() {
            unregister(this)
        }
    }

    override fun registerCommand(command: CommandStructure, executor: CommandExecutor, completer: CommandCompleter, commandBuilder: CommandBase.() -> Unit) {
        val entry = Command(command, executor, completer, commandBuilder).apply { ownerContext = context }
        synchronized(stateLock) {
            if (closed || context.isClosed) {
                return
            }
            ownedCommands.add(entry)
            register(entry)
        }
    }

    override fun unknownCommand(sender: ProxyCommandSender, command: String, state: Int) {
        sender.sendMessage("$command<--[HERE]")
    }

    override fun unregisterCommand(command: String) {
        val matched = ArrayList<Command>()
        synchronized(stateLock) {
            for (entry in ownedCommands) {
                if (entry.aliases.any { it.equals(command, ignoreCase = true) }) {
                    matched.add(entry)
                }
            }
            ownedCommands.removeAll(matched.toSet())
        }
        matched.forEach { unregister(it) }
    }

    override fun unregisterCommands() {
        val snapshot: List<Command>
        synchronized(stateLock) {
            snapshot = ArrayList(ownedCommands)
            ownedCommands.clear()
        }
        snapshot.forEach { unregister(it) }
    }

    override fun close() {
        val snapshot: List<Command>
        synchronized(stateLock) {
            if (closed) {
                return
            }
            closed = true
            snapshot = ArrayList(ownedCommands)
            ownedCommands.clear()
        }
        snapshot.forEach { unregister(it) }
    }
}
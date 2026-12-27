package taboolib.platform

import com.velocitypowered.api.command.SimpleCommand
import net.kyori.adventure.audience.Audience
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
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
 * taboolib.platform.VelocityCommand
 */
class VelocityCommand(private val context: PluginContext) : PlatformCommand, AutoCloseable {

    constructor() : this(TabooLib.activeContext())

    private val stateLock = Any()
    private val ownedEntries = CopyOnWriteArrayList<List<String>>()
    val registeredCommands = CopyOnWriteArrayList<String>()

    @Volatile
    private var closed = false

    init {
        context.registerCloseableOnce(VelocityCommand::class.java, this)
    }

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
        val server = VelocityRuntime.host(ctx).server
        val owner = VelocityRuntime.nativePlugin(ctx)
        val permission = command.permission.ifEmpty { null }
        val meta = server.commandManager.metaBuilder(command.name)
            .aliases(*command.aliases.toTypedArray())
            .plugin(owner)
            .build()
        val simpleCommand = object : SimpleCommand {

            override fun execute(invocation: SimpleCommand.Invocation) {
                if (closed || ctx.isClosed) return
                ScopedContext.runWith(ctx) {
                    executor.execute(getAdapterService(ctx).adaptCommandSender(invocation.source()), command, command.name, invocation.arguments())
                }
            }

            override fun suggest(invocation: SimpleCommand.Invocation): MutableList<String> {
                if (closed || ctx.isClosed) return mutableListOf()
                return ScopedContext.callWith(ctx) {
                    val args = invocation.arguments().toMutableList().takeIf { it.isNotEmpty() } ?: mutableListOf("")
                    completer.execute(getAdapterService(ctx).adaptCommandSender(invocation.source()), command, command.name, args.toTypedArray())?.toMutableList() ?: mutableListOf()
                }
            }

            override fun hasPermission(invocation: SimpleCommand.Invocation): Boolean {
                return permission == null || invocation.source().hasPermission(permission)
            }
        }
        server.commandManager.register(meta, simpleCommand)
        val names = ArrayList<String>(1 + command.aliases.size).apply {
            add(command.name)
            addAll(command.aliases)
        }
        var rollback = false
        synchronized(stateLock) {
            if (closed || ctx.isClosed) {
                rollback = true
            } else {
                ownedEntries.add(names)
                registeredCommands.addAll(names)
            }
        }
        if (rollback) {
            for (name in names) {
                runCatching { server.commandManager.unregister(name) }
            }
        }
    }

    override fun unregisterCommand(command: String) {
        val namesToUnregister = ArrayList<String>()
        synchronized(stateLock) {
            val matchedGroups = ownedEntries.filter { group -> group.any { it.equals(command, ignoreCase = true) } }
            if (matchedGroups.isNotEmpty()) {
                ownedEntries.removeAll(matchedGroups.toSet())
                for (group in matchedGroups) {
                    namesToUnregister.addAll(group)
                    registeredCommands.removeAll(group.toSet())
                }
            } else {
                val direct = registeredCommands.filter { it.equals(command, ignoreCase = true) }
                if (direct.isNotEmpty()) {
                    namesToUnregister.addAll(direct)
                    registeredCommands.removeAll(direct.toSet())
                }
            }
        }
        if (namesToUnregister.isEmpty()) {
            return
        }
        val cm = VelocityRuntime.proxyServer(context).commandManager
        for (name in namesToUnregister) {
            runCatching { cm.unregister(name) }
        }
    }

    override fun unregisterCommands() {
        val snapshot: List<String>
        synchronized(stateLock) {
            snapshot = ArrayList(registeredCommands)
            registeredCommands.clear()
            ownedEntries.clear()
        }
        if (snapshot.isEmpty()) return
        val cm = VelocityRuntime.proxyServer(context).commandManager
        for (name in snapshot) {
            runCatching { cm.unregister(name) }
        }
    }

    override fun close() {
        val snapshot: List<String>
        synchronized(stateLock) {
            if (closed) return
            closed = true
            snapshot = ArrayList(registeredCommands)
            registeredCommands.clear()
            ownedEntries.clear()
        }
        if (snapshot.isEmpty()) return
        runCatching {
            val cm = VelocityRuntime.proxyServer(context).commandManager
            for (name in snapshot) {
                runCatching { cm.unregister(name) }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun unknownCommand(sender: ProxyCommandSender, command: String, state: Int) {
        when (state) {
            1 -> sender.cast<Audience>().sendMessage(Component.translatable("command.unknown.command", TextColor.color(0xFF5555)))
            2 -> sender.cast<Audience>().sendMessage(Component.translatable("command.unknown.argument", TextColor.color(0xFF5555)))
            else -> return
        }
        val components = ArrayList<Component>()
        components += Component.text(command)
        components += Component.translatable("command.context.here", TextColor.color(0xFF5555), TextDecoration.ITALIC)
        sender.cast<Audience>().sendMessage(Component.join(Component.empty(), components))
    }
}

package taboolib.platform

import net.minecrell.terminalconsole.SimpleTerminalConsole
import org.jline.reader.Candidate
import org.jline.reader.LineReader
import org.jline.reader.LineReaderBuilder
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.command
import taboolib.common.platform.function.info
import taboolib.common.platform.function.pluginId
import taboolib.common.platform.function.pluginVersion
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.kernel.KernelHostHandler

/**
 * @author Score2
 * @since 2022/06/08 13:37
 */
@Awake
@KernelScoped
@PlatformSide(Platform.APPLICATION)
object AppConsole : SimpleTerminalConsole(), ProxyCommandSender {

    private val threadLock = Any()

    @Volatile
    private var running = false

    @Volatile
    private var consoleThread: Thread? = null

    private val hostHandler = object : KernelHostHandler {
        override fun id(): String {
            return "taboolib:app-console"
        }

        override fun onKernelStart(hostContext: PluginContext) {
            registerBuiltInCommands()
            startReaderThread()
        }

        override fun onHostHandoff(oldHost: PluginContext, newHost: PluginContext) {
            registerBuiltInCommands()
        }

        override fun onKernelStop(lastHost: PluginContext) {
            stopReaderThread()
        }
    }

    init {
        KernelHooks.registerKernelHandler(hostHandler)
    }

    override var isOp = true
    override val name = "CONSOLE"
    override val origin: Any = this

    private fun registerBuiltInCommands() {
        command("about", description = "about this server") {
            execute<ProxyCommandSender> { sender, _, _ ->
                sender.sendMessage("$pluginId v$pluginVersion")
                sender.sendMessage("There are console application booting by TabooLib")
            }
        }
        command("help", aliases = listOf("?"), description = "suggest commands") {
            execute<ProxyCommandSender> { sender, _, _ ->
                sender.sendMessage("Commands:")
                AppCommand.commands.forEach {
                    val alias = if (it.command.aliases.isNotEmpty()) " (${it.command.aliases.joinToString(",")})" else ""
                    val desc = if (it.command.description.isNotBlank()) " - ${it.command.description}" else ""
                    sender.sendMessage("✦ ${it.command.name}$alias$desc")
                }
            }
        }
        command("stop", aliases = listOf("shutdown"), description = "stop the server") {
            execute<ProxyCommandSender> { _, _, _ ->
                this@AppConsole.shutdown()
            }
        }
    }

    private fun startReaderThread() {
        synchronized(threadLock) {
            running = true
            val existing = consoleThread
            if (existing != null && existing.isAlive) {
                return
            }
            val thread = object : Thread("console handler") {
                override fun run() {
                    try {
                        AppConsole.start()
                    } finally {
                        synchronized(threadLock) {
                            if (consoleThread === this) {
                                consoleThread = null
                            }
                        }
                    }
                }
            }
            thread.isDaemon = true
            consoleThread = thread
            thread.start()
        }
    }

    private fun stopReaderThread() {
        val toInterrupt: Thread?
        synchronized(threadLock) {
            running = false
            toInterrupt = consoleThread
            consoleThread = null
        }
        toInterrupt?.interrupt()
    }

    private inline fun <T> withHostContext(crossinline block: () -> T): T? {
        val active = TabooLib.activeContextOrNull()
        if (active != null && !active.isClosed) {
            return block()
        }
        val host = KernelHooks.getCurrentHost()?.takeIf { !it.isClosed } ?: return null
        return ScopedContext.callWith(host) {
            block()
        }
    }

    override fun isRunning(): Boolean {
        if (!running) {
            return false
        }
        val ctx = TabooLib.activeContextOrNull() ?: KernelHooks.getCurrentHost() ?: return false
        return !ctx.isClosed && !TabooLib.isStopped(ctx)
    }

    override fun buildReader(builder: LineReaderBuilder): LineReader {
        val appName = withHostContext { pluginId } ?: "application"
        builder
            .appName(appName)
            .completer { _, line, candidates ->
                val buffer = line.line()
                withHostContext {
                    AppCommand.suggest(buffer).forEach { candidates.add(Candidate(it)) }
                }
            }.option(LineReader.Option.COMPLETE_IN_WORD, true)
        return super.buildReader(builder)
    }

    override fun runCommand(command: String) {
        withHostContext {
            AppCommand.runCommand(command)
        }
    }

    override fun shutdown() {
        withHostContext { (TabooLib.activeContext().nativePlugin as AutoCloseable).close() }
    }

    override fun hasPermission(permission: String): Boolean {
        return true
    }

    override fun isOnline(): Boolean {
        return true
    }

    override fun performCommand(command: String): Boolean {
        return withHostContext {
            AppCommand.runCommand(command)
            true
        } ?: false
    }

    override fun sendMessage(message: String) {
        val text = if (message.contains("§")) stripColor(message) else message
        if (withHostContext { info(text) } == null) {
            println(text)
        }
    }

    fun stripColor(message: String): String {
        val filteredMessage = StringBuilder()
        var skip = false
        for (char in message) {
            if (char == '§') {
                skip = true
            } else if (skip) {
                // 判断 § 后面的东西
                if (char.isLetterOrDigit()) {
                    skip = false
                } else {
                    filteredMessage.append('§').append(char)
                    skip = false
                }
            } else {
                filteredMessage.append(char)
            }
        }
        return filteredMessage.toString()
    }
}
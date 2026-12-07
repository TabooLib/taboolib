package taboolib.verification.common.platform

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.tabooproject.reflex.ReflexClass
import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.*
import taboolib.common.platform.command.component.CommandBase
import taboolib.common.platform.command.component.CommandComponentLiteral
import taboolib.common.platform.service.PlatformCommand
import taboolib.verification.common.CommonSandbox
import taboolib.verification.common.WithCommonSandbox

@WithCommonSandbox
class SimpleCommandRegisterSpec {

    @CommandHeader(name = "tool")
    class Root(id: String) {
        @CommandBody val admin = Group(id)
        @CommandBody val main = mainCommand { literal("home-$id") }
    }

    class Group(id: String) {
        @CommandBody(aliases = ["go"]) val run = subCommand { literal(id) }
        @CommandBody(aliases = ["again"]) val repeat = run
    }

    private class Commands : PlatformCommand {
        lateinit var builder: CommandBase.() -> Unit
        override fun registerCommand(command: CommandStructure, executor: CommandExecutor, completer: CommandCompleter, commandBuilder: CommandBase.() -> Unit) {
            assertEquals("tool", command.name)
            builder = commandBuilder
        }
        override fun unregisterCommand(command: String) = Unit
        override fun unregisterCommands() = Unit
        override fun unknownCommand(sender: ProxyCommandSender, command: String, state: Int) = Unit
    }

    @Test
    fun `nested instance and shared body aliases stay bound to each registration`(sandbox: CommonSandbox) {
        val visitor = SimpleCommandRegister()
        val root = ReflexClass.of(Root::class.java)
        val hosts = listOf("alpha", "beta").associateWith { id ->
            val plugin = sandbox.createPlugin(id)
            val commands = Commands()
            PlatformFactory.registerService<PlatformCommand>(commands, plugin.ctx)
            TabooLib.getAwakenedClasses(plugin.ctx)[Root::class.java.name] = Root(id)
            plugin.scoped { visitor.visitEnd(root) }
            commands
        }
        for ((id, commands) in hosts) {
            val children = CommandBase().apply(commands.builder).children.map { it as CommandComponentLiteral }
            assertEquals(listOf("home-$id", "admin"), children.map { it.aliases.first() })
            val leaves = children.last().children.map { it as CommandComponentLiteral }
            assertEquals(setOf(listOf("run", "go"), listOf("repeat", "again")), leaves.map { it.aliases.toList() }.toSet())
            for (leaf in leaves) assertEquals(id, (leaf.children.single() as CommandComponentLiteral).aliases.single())
        }
    }
}

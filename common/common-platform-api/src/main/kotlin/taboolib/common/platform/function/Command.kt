package taboolib.common.platform.function

import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.command.CommandCompleter
import taboolib.common.platform.command.CommandExecutor
import taboolib.common.platform.command.CommandStructure
import taboolib.common.platform.command.component.CommandBase
import taboolib.common.platform.service.PlatformCommand
import taboolib.common.runtime.PluginContext

inline val commandService: PlatformCommand
    get() = getCommandService(TabooLib.callerContext())

fun getCommandService(ctx: PluginContext): PlatformCommand {
    return PlatformFactory.services(ctx)?.command ?: PlatformFactory.getService(ctx)
}

/**
 * 注册一个命令
 */
@Suppress("NOTHING_TO_INLINE")
inline fun registerCommand(
    command: CommandStructure,
    executor: CommandExecutor,
    completer: CommandCompleter,
    noinline commandBuilder: CommandBase.() -> Unit,
) {
    registerCommand(command, executor, completer, commandBuilder, TabooLib.callerContext())
}

fun registerCommand(
    command: CommandStructure,
    executor: CommandExecutor,
    completer: CommandCompleter,
    commandBuilder: CommandBase.() -> Unit,
    ctx: PluginContext,
) {
    getCommandService(ctx).registerCommand(command, executor, completer, commandBuilder)
}

/**
 * 注销一个命令
 */
@Suppress("NOTHING_TO_INLINE")
inline fun unregisterCommand(command: CommandStructure) {
    unregisterCommand(command, TabooLib.callerContext())
}

fun unregisterCommand(command: CommandStructure, ctx: PluginContext) {
    unregisterCommand(command.name, ctx)
    command.aliases.forEach { unregisterCommand(it, ctx) }
}

/**
 * 注销一个命令
 */
@Suppress("NOTHING_TO_INLINE")
inline fun unregisterCommand(command: String) {
    unregisterCommand(command, TabooLib.callerContext())
}

fun unregisterCommand(command: String, ctx: PluginContext) {
    getCommandService(ctx).unregisterCommand(command)
}

/**
 * 注销所有命令
 */
@Suppress("NOTHING_TO_INLINE")
inline fun unregisterCommands() {
    unregisterCommands(TabooLib.callerContext())
}

fun unregisterCommands(ctx: PluginContext) {
    getCommandService(ctx).unregisterCommands()
}

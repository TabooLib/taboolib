package taboolib.common.platform.command.component

import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.CommandContext
import taboolib.common.platform.command.CommandStructure
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.service.PlatformCommand
import taboolib.common.util.t

@Suppress("DuplicatedCode")
class CommandBase : CommandComponent(-1, false) {

    /** 兼容 [setResult] 的线程局部执行上下文，保证同一 [CommandBase] 可跨线程安全复用。 */
    private val activeContext = ThreadLocal<CommandContext<*>>()

    internal var commandIncorrectSender: CommandUnknownNotify<*> =
        CommandUnknownNotify(ProxyCommandSender::class.java) { sender, _, _, _ ->
            sender.sendMessage(
                """
                    §c不匹配的命令发送者类型。
                    §cIncorrect sender for command.
                """.t()
            )
        }

    internal var commandIncorrectCommand: CommandUnknownNotify<*> =
        CommandUnknownNotify(ProxyCommandSender::class.java) { _, context, index, state ->
            val args = context.realArgs.take(index.coerceAtLeast(0))
            var str = context.name
            if (args.size > 1) {
                str += " "
                str += args.dropLast(1).joinToString(" ").trim()
            }
            if (str.length > 10) {
                str = "...${str.substring(str.length - 10, str.length)}"
            }
            if (args.isNotEmpty()) {
                str += " "
                str += "§c§n${args.last()}"
            }
            val command = runCatching { PlatformFactory.getService<PlatformCommand>() }.getOrNull()
            if (command != null && command.isSupportedUnknownCommand()) {
                command.unknownCommand(context.sender(), str, state)
            } else {
                when (state) {
                    1 -> context.sender().sendMessage(
                        """
                            §c未知或不完整的命令，错误见下
                            §cUnknown or incomplete command, see below for error
                        """.t()
                    )
                    2 -> context.sender().sendMessage(
                        """
                            §c命令参数错误
                            §cIncorrect argument for command
                        """.t()
                    )
                }
                context.sender().sendMessage(
                    """
                        §7$str§r§c§o<--[这里]
                        §7$str§r§c§o<--[HERE]
                    """.t()
                )
            }
        }

    fun execute(context: CommandContext<*>): Boolean {
        context.result = true
        val previous = activeContext.get()
        activeContext.set(context)
        try {
            // 空参数是一种特殊的状态，指的是玩家输入根命令且不附带任何参数，例如 [/test] 而不是 [/test ]
            if (context.realArgs.isEmpty()) {
                // 获取下级节点
                val children = findChildren(context)
                // 下级节点为空 || 下级节点存在可选（optional）|| 当前节点存在执行器
                return if (children.isEmpty() || children.any { it.optional } || commandExecutor != null) {
                    context.index = 0
                    // 缺少 execute 代码块
                    if (commandExecutor == null) {
                        context.sender().sendMessage(
                            """
                                §c空命令（无执行器）。
                                §cEmpty command (no executor).
                            """.t()
                        )
                    } else {
                        commandExecutor!!.exec(this, context, "")
                    }
                    context.result
                } else {
                    commandIncorrectCommand.exec(context, -1, 1)
                    false
                }
            }
            fun process(cur: Int, component: CommandComponent): Boolean {
                // 更新参数内容
                context.index = cur
                context.currentComponent = component
                // 检索节点
                val find = component.findChildren(context, context.realArgs[cur])
                return if (find != null) {
                    // 获取下级节点
                    val children = find.findChildren(context)
                    // 存在下级输入参数 && 下级节点有效
                    if (cur + 1 < context.realArgs.size && children.isNotEmpty()) {
                        process(cur + 1, find)
                    } else {
                        val resolved = resolveExecutorOwner(find)
                        // 下级节点为空 || 下级节点存在可选（optional）|| 当前节点或可选链祖先存在执行器
                        if (children.isEmpty() || children.any { it.optional } || resolved != null) {
                            context.currentComponent = find
                            // 缺少 execute 代码块
                            if (resolved == null) {
                                context.sender().sendMessage(
                                    """
                                        §c空命令（无执行器）。
                                        §cEmpty command (no executor).
                                    """.t()
                                )
                            } else {
                                val (owner, executor) = resolved
                                val argument = if (owner.index >= 0) context.args()[owner.index] else ""
                                executor.exec(this, context, argument)
                            }
                            context.result
                        } else {
                            commandIncorrectCommand.exec(context, cur + 1, 1)
                            false
                        }
                    }
                } else {
                    commandIncorrectCommand.exec(context, cur + 1, 2)
                    false
                }
            }
            return process(0, this)
        } finally {
            if (previous == null) activeContext.remove() else activeContext.set(previous)
        }
    }

    fun suggest(context: CommandContext<*>): List<String>? {
        // 空参数不需要触发补全机制
        if (context.realArgs.isEmpty()) {
            return null
        }
        fun process(cur: Int, component: CommandComponent): List<String>? {
            context.index = cur
            context.currentComponent = component
            // 获取当前输入参数
            val current = context.realArgs[cur]
            // 检索节点
            val find = component.findChildren(context, current)
            if (find != null) {
                context.currentComponent = find
            }
            return when {
                find != null && cur + 1 < context.realArgs.size -> {
                    process(cur + 1, find)
                }
                cur + 1 == context.realArgs.size -> {
                    val suggest = component.findChildren(context).flatMap {
                        when (it) {
                            is CommandComponentLiteral -> if (it.hidden) emptyList() else it.aliases.toList()
                            is CommandComponentDynamic -> it.commandSuggestion?.exec(context) ?: emptyList()
                            else -> emptyList()
                        }
                    }
                    suggest.filter { current.isEmpty() || it.contains(current, ignoreCase = true) }.ifEmpty { null }
                }
                else -> null
            }
        }
        return process(0, this)
    }

    /**
     * 直接对当前命令树执行一次分发（适用于内核命令或无平台环境的直接调用与测试）。
     */
    fun dispatch(
        sender: ProxyCommandSender,
        args: Array<String>,
        name: String = "",
        command: CommandStructure = defaultStructure(name),
        newParser: Boolean = command.newParser,
    ): Boolean {
        return execute(CommandContext(sender, command, name, this, newParser, args))
    }

    /**
     * 直接对当前命令树计算 Tab 补全候选项（空参数自动按顶层候选补全）。
     */
    fun complete(
        args: Array<String>,
        sender: ProxyCommandSender = HEADLESS_SENDER,
        name: String = "",
        command: CommandStructure = defaultStructure(name),
        newParser: Boolean = command.newParser,
    ): List<String> {
        val rawArgs = if (args.isEmpty()) arrayOf("") else args
        return suggest(CommandContext(sender, command, name, this, newParser, rawArgs)).orEmpty()
    }

    fun incorrectSender(function: (sender: ProxyCommandSender, context: CommandContext<ProxyCommandSender>) -> Unit) {
        this.commandIncorrectSender = CommandUnknownNotify(ProxyCommandSender::class.java) { sender, context, _, _ -> function(sender, context) }
    }

    fun incorrectCommand(function: (sender: ProxyCommandSender, context: CommandContext<ProxyCommandSender>, index: Int, state: Int) -> Unit) {
        this.commandIncorrectCommand = CommandUnknownNotify(ProxyCommandSender::class.java, function)
    }

    fun setResult(value: Boolean) {
        activeContext.get()?.result = value
    }

    /**
     * 沿可选动态参数链向上解析执行器归属节点：
     * 仅跨越 `optional = true` 的 [CommandComponentDynamic]，避免未配置执行器的明文子命令误继承父级帮助处理器。
     */
    private fun resolveExecutorOwner(component: CommandComponent): Pair<CommandComponent, CommandExecutor<*>>? {
        var cur: CommandComponent? = component
        while (cur != null) {
            val executor = cur.commandExecutor
            if (executor != null) {
                return cur to executor
            }
            if (cur is CommandComponentDynamic && cur.optional) {
                cur = cur.parent
            } else {
                return null
            }
        }
        return null
    }

    companion object {

        private val HEADLESS_SENDER = object : ProxyCommandSender {
            override val origin: Any = this
            override val name: String = "console"
            override var isOp: Boolean
                get() = true
                set(_) {}

            override fun isOnline(): Boolean {
                return true
            }
            override fun sendMessage(message: String) {}
            override fun performCommand(command: String): Boolean {
                return false
            }
            override fun hasPermission(permission: String): Boolean {
                return true
            }
        }

        private fun defaultStructure(name: String): CommandStructure {
            return CommandStructure(
                name = name,
                aliases = emptyList(),
                description = "",
                usage = "",
                permission = "",
                permissionMessage = "",
                permissionDefault = PermissionDefault.OP,
                permissionChildren = emptyMap(),
                newParser = false,
            )
        }
    }
}

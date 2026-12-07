package taboolib.common.platform.command

import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.command.component.CommandArg
import taboolib.common.platform.command.component.CommandBase
import taboolib.common.platform.command.component.CommandComponent
import taboolib.common.platform.command.component.CommandComponentDynamic
import taboolib.common.platform.command.component.CommandComponentLiteral
import taboolib.common.platform.function.adaptCommandSender
import taboolib.common.util.getFirst
import taboolib.common.util.t

/**
 * TabooLib
 * taboolib.module.command.CommandContext
 *
 * @author sky
 * @since 2021/6/25 10:02 上午
 */
data class CommandContext<T>(
    private val sender: T,
    val command: CommandStructure,
    val name: String,
    val commandCompound: CommandBase,
    val newParser: Boolean,
    internal var rawArgs: Array<String>,
    internal var index: Int = 0,
    internal var currentComponent: CommandComponent? = null,
) {

    /** 命令行解析器 */
    internal val lineParser = if (newParser) CommandLineParser(rawArgs.joinToString(" ")).parse() else null

    /** 本次命令执行返回值（线程隔离，替代原先保存在 CommandBase 上的可变状态）。 */
    internal var result: Boolean = true

    /** 设置本次命令执行的返回值。 */
    fun setResult(value: Boolean) {
        result = value
        commandCompound.setResult(value)
    }

    /**
     * 实际参数
     * 用于进行命令逻辑判断，与 rawArgs 不同，rawArgs 表示用户输入参数
     */
    internal val realArgs = if (lineParser != null) {
        var lineArgs = lineParser.args.toTypedArray()
        // 若最后一个参数为空，则添加一个空字符串
        if (rawArgs.lastOrNull()?.isBlank() == true) {
            lineArgs += ""
        }
        lineArgs
    } else {
        rawArgs
    }

    /** 获取命令发送者 */
    fun sender(): ProxyCommandSender {
        return if (sender is ProxyCommandSender) sender else adaptCommandSender(sender as Any)
    }

    /**
     * 获取命令发送者（强制转换为玩家类型）
     * @throws ClassCastException 如果发送者不是玩家
     */
    fun player(): ProxyPlayer {
        return sender() as ProxyPlayer
    }

    /**
     * 检查命令发送者是否持有权限
     * @param permission 权限
     * @return 是否持有权限
     */
    fun checkPermission(permission: String): Boolean {
        return sender().hasPermission(permission)
    }

    /**
     * 是否持有选项
     * @param id 选项名称
     * @return 是否持有选项
     * @throws IllegalStateException 如果当前命令不支持新的命令解析器
     */
    fun hasOption(id: String): Boolean {
        lineParser ?: error(
            """
                这个命令不支持新的命令解析器。
                This command does not support the new parser.
            """.t()
        )
        return lineParser.options.containsKey(id)
    }

    /**
     * 获取选项
     * @param id 选项名称
     * @return 选项值
     * @throws IllegalStateException 如果当前命令不支持新的命令解析器
     */
    fun option(vararg id: String): String? {
        lineParser ?: error(
            """
                这个命令不支持新的命令解析器。
                This command does not support the new parser.
            """.t()
        )
        return id.getFirst { lineParser.options[it] }
    }

    /**
     * 获取所有选项
     * @return 选项列表
     * @throws IllegalStateException 如果当前命令不支持新的命令解析器
     */
    fun options(): Map<String, String> {
        lineParser ?: error(
            """
                这个命令不支持新的命令解析器。
                This command does not support the new parser.
            """.t()
        )
        return lineParser.options
    }

    /**
     * 取全部参数，对当前位置之后的参数进行拼接
     * @return 全部参数
     */
    fun args(): Array<String> {
        val source = if (lineParser != null) realArgs else rawArgs
        val arr = source.filterIndexed { i, _ -> i <= index }.toTypedArray()
        // 末尾 dynamic 需吞掉剩余 token，与旧解析器一致；新解析器匹配仍用 realArgs 逐词，取值在此合并
        val tail = source.filterIndexed { i, _ -> i > index }.joinToString(" ")
        arr[index] = "${arr[index]} $tail".trim()
        return arr
    }

    /**
     * 取当前位置参数，对当前位置之后的参数进行拼接
     * @return 当前位置参数
     */
    fun self(): String {
        return args()[index]
    }

    /**
     * 根据节点名称获取输入参数（若不存在则抛出异常）
     *
     * @param id 节点名称
     * @return 指定位置的输入参数
     * @throws IllegalStateException 参数不存在
     */
    operator fun get(id: String): String {
        return getOrNull(id) ?: error(
            """
                参数 $id 不存在。
                Parameter $id not found.
            """.t()
        )
    }

    /**
     * 根据节点名称获取输入参数
     *
     * @param id 节点名称
     * @return 指定位置的输入参数
     */
    fun getOrNull(id: String): String? {
        fun process(compound: CommandComponent): Int {
            val find = when (compound) {
                is CommandComponentLiteral -> compound.aliases.contains(id)
                is CommandComponentDynamic -> compound.comment == id
                else -> false
            }
            return if (find) compound.index else process(compound.parent ?: return -1)
        }

        val idx = process(currentComponent ?: return null)
        if (idx == -1) {
            return null
        }
        return args()[idx]
    }

    /**
     * 按强类型必填参数句柄读取参数值。
     *
     * @param arg 必填参数句柄
     * @return 解析后的非空参数值
     * @throws IllegalStateException 参数不存在
     */
    operator fun <V : Any> get(arg: CommandArg.Required<V>): V {
        val raw = getByComponent(arg.component) ?: error(
            """
                参数 ${arg.name} 不存在。
                Parameter ${arg.name} not found.
            """.t()
        )
        return arg.parser(raw)
    }

    /**
     * 按强类型可选参数句柄读取参数值；未传入时返回 `null`。
     *
     * @param arg 可选参数句柄
     * @return 解析后的参数值，或 `null`
     */
    operator fun <V : Any> get(arg: CommandArg.Optional<V>): V? {
        val raw = getByComponent(arg.component) ?: return null
        return arg.parser(raw)
    }

    private fun getByComponent(target: CommandComponentDynamic): String? {
        var cur = currentComponent
        while (cur != null) {
            if (cur === target) {
                return args()[cur.index]
            }
            cur = cur.parent
        }
        return null
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CommandContext<*>) return false
        if (sender != other.sender) return false
        if (command != other.command) return false
        if (name != other.name) return false
        if (commandCompound != other.commandCompound) return false
        if (newParser != other.newParser) return false
        if (!rawArgs.contentEquals(other.rawArgs)) return false
        if (index != other.index) return false
        if (currentComponent != other.currentComponent) return false
        if (lineParser != other.lineParser) return false
        return true
    }

    override fun hashCode(): Int {
        var result = sender?.hashCode() ?: 0
        result = 31 * result + command.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + commandCompound.hashCode()
        result = 31 * result + newParser.hashCode()
        result = 31 * result + rawArgs.contentHashCode()
        result = 31 * result + index
        result = 31 * result + (currentComponent?.hashCode() ?: 0)
        result = 31 * result + (lineParser?.hashCode() ?: 0)
        return result
    }
}
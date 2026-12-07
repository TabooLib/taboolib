package taboolib.expansion

import taboolib.common.platform.command.component.CommandComponent

object CommandHelper {

    fun space(n: Int) = " ".repeat(n.coerceAtLeast(0))

    /**
     * 构建命令帮助文本（纯字符串，不依赖平台 sender）
     *
     * @param commandName 命令名称
     * @param rootChildren 根节点的子节点列表（已过滤权限和隐藏）
     * @param langResolver 将 @key 风格的注释解析为实际文本，默认原样返回
     */
    fun buildHelperText(
        commandName: String,
        rootChildren: List<CommandComponent>,
        langResolver: (String) -> String = { it },
    ): String = CommandHelpRenderer(commandName, showDescriptions = false, langResolver = langResolver).render(rootChildren)

    /**
     * 构建带描述的命令帮助文本（纯字符串，不依赖平台 sender）
     *
     * @param commandName 命令名称
     * @param rootChildren 根节点的子节点列表（已过滤权限和隐藏）
     * @param langResolver 将 @key 风格的注释/描述解析为实际文本，默认原样返回
     */
    fun buildDescriptionHelperText(
        commandName: String,
        rootChildren: List<CommandComponent>,
        langResolver: (String) -> String = { it },
    ): String = CommandHelpRenderer(commandName, showDescriptions = true, langResolver = langResolver).render(rootChildren)
}

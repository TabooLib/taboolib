package taboolib.expansion

import taboolib.common.platform.command.component.CommandComponent
import taboolib.common.platform.command.component.CommandComponentDynamic
import taboolib.common.platform.command.component.CommandComponentLiteral

internal class CommandHelpRenderer(
    private val commandName: String,
    private val showDescriptions: Boolean,
    private val childFilter: (CommandComponent) -> Boolean = ::isVisible,
    private val langResolver: (String) -> String,
) {

    fun render(roots: List<CommandComponent>): String = buildString {
        append("§cUsage: /$commandName")
        appendChildren(roots, CommandHelper.space(8), optional = false, description = "")
    }

    private fun StringBuilder.appendChildren(
        nodes: List<CommandComponent>, prefix: String, optional: Boolean, description: String,
    ) {
        nodes.forEachIndexed { index, node ->
            var childPrefix = prefix
            var childOptional = optional
            var childDescription = description
            when (node) {
                is CommandComponentLiteral -> {
                    if (nodes.size == 1) {
                        append(' ')
                    } else {
                        val last = index == nodes.lastIndex
                        appendLine().append(prefix).append(if (last) "§7└── " else "§7├── ")
                        childPrefix += if (last) "    " else "§7│   "
                    }
                    append("§c${node.aliases.first()}")
                    childOptional = false
                    childDescription = node.description
                }
                is CommandComponentDynamic -> {
                    childOptional = optional || node.optional
                    val value = resolve(node.comment)
                    append(if (childOptional) " §8[<$value>]" else " §7<$value>")
                    childDescription = node.description.ifEmpty { description }
                }
            }
            val children = node.children.filter(childFilter)
            if (children.isNotEmpty()) {
                appendChildren(children, childPrefix, childOptional, childDescription)
            } else if (showDescriptions && childDescription.isNotEmpty()) {
                append(" §7- §c${resolve(childDescription)}")
            }
        }
    }

    private fun resolve(text: String) = if (text.startsWith('@')) langResolver(text.substring(1)) else text

    companion object {
        fun isVisible(node: CommandComponent) = node !is CommandComponentLiteral || !node.hidden
    }
}

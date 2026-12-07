@file:JvmName("CommandHelperKt")

package taboolib.expansion

import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.component.CommandComponent
import taboolib.module.lang.asLangText

fun CommandComponent.createHelper(checkPermissions: Boolean = true) {
    registerHelper(checkPermissions, showDescriptions = false)
}

/**
 * 创建命令描述帮助
 */
fun CommandComponent.createDescriptionHelper(checkPermissions: Boolean = true) {
    registerHelper(checkPermissions, showDescriptions = true)
}

private fun CommandComponent.registerHelper(checkPermissions: Boolean, showDescriptions: Boolean) {
    execute<ProxyCommandSender> { sender, context, _ ->
        val visible: (CommandComponent) -> Boolean = { node ->
            CommandHelpRenderer.isVisible(node) && (!checkPermissions || sender.hasPermission(node.permission))
        }
        val renderer = CommandHelpRenderer(context.command.name, showDescriptions, visible) { sender.asLangText(it) }
        val roots = context.commandCompound.children.filter(visible)
        renderer.render(roots).lineSequence().forEach { sender.sendMessage(it) }
    }
}

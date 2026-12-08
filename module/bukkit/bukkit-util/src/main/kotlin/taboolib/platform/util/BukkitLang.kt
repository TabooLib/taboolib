package taboolib.platform.util

import org.bukkit.command.CommandSender
import taboolib.common.TabooLib
import taboolib.common.platform.function.adaptCommandSender
import taboolib.module.lang.asLangText
import taboolib.module.lang.asLangTextList
import taboolib.module.lang.asLangTextOrNull
import taboolib.module.lang.sendLang

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.sendLang(node: String, vararg args: Any) {
    adaptCommandSender(this).sendLang(node, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.asLangTextOrNull(node: String, vararg args: Any): String? {
    return adaptCommandSender(this).asLangTextOrNull(node, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.asLangText(node: String, vararg args: Any): String {
    return adaptCommandSender(this).asLangText(node, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.asLangTextList(node: String, vararg args: Any): List<String> {
    return adaptCommandSender(this).asLangTextList(node, *args, ctx = TabooLib.callerContext())
}
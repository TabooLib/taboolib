package taboolib.platform.util

import org.bukkit.command.CommandSender
import taboolib.common.TabooLib
import taboolib.common.platform.function.adaptCommandSender
import taboolib.module.lang.*

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.sendInfo(node: String, vararg args: Any) {
    adaptCommandSender(this).sendLang(Level.INFO, node, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.sendWarn(node: String, vararg args: Any) {
    adaptCommandSender(this).sendLang(Level.WARN, node, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.sendError(node: String, vararg args: Any) {
    adaptCommandSender(this).sendLang(Level.ERROR, node, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.sendLang(level: Level, node: String, vararg args: Any) {
    adaptCommandSender(this).sendLang(level, node, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.sendInfoMessage(message: String, vararg args: Any) {
    adaptCommandSender(this).sendMessage(Level.INFO, message, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.sendWarnMessage(message: String, vararg args: Any) {
    adaptCommandSender(this).sendMessage(Level.WARN, message, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.sendErrorMessage(message: String, vararg args: Any) {
    adaptCommandSender(this).sendMessage(Level.ERROR, message, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.sendMessage(level: Level, message: String, vararg args: Any) {
    adaptCommandSender(this).sendMessage(level, message, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.asLangText(level: Level, node: String, vararg args: Any): String {
    return adaptCommandSender(this).asLangText(level, node, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun CommandSender.asLangTextList(level: Level, node: String, vararg args: Any): List<String> {
    return adaptCommandSender(this).asLangTextList(level, node, *args, ctx = TabooLib.callerContext())
}
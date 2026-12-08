package taboolib.module.lang

import taboolib.common.TabooLib
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.runtime.PluginContext
import taboolib.common.util.replaceWithOrder
import taboolib.module.chat.colored

@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.sendInfo(node: String, vararg args: Any) {
    sendLang(Level.INFO, node, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.sendWarn(node: String, vararg args: Any) {
    sendLang(Level.WARN, node, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.sendError(node: String, vararg args: Any) {
    sendLang(Level.ERROR, node, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.sendLang(level: Level, node: String, vararg args: Any) {
    sendLang(level, node, *args, ctx = TabooLib.callerContext())
}

fun ProxyCommandSender.sendLang(level: Level, node: String, vararg args: Any, ctx: PluginContext) {
    asLangTextList(level, node, *args, ctx = ctx).forEach { sendMessage(it) }
}

@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.sendInfoMessage(message: String, vararg args: Any) {
    sendMessage(Level.INFO, message, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.sendWarnMessage(message: String, vararg args: Any) {
    sendMessage(Level.WARN, message, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.sendErrorMessage(message: String, vararg args: Any) {
    sendMessage(Level.ERROR, message, *args, ctx = TabooLib.callerContext())
}

@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.sendMessage(level: Level, message: String, vararg args: Any) {
    sendMessage(level, message, *args, ctx = TabooLib.callerContext())
}

fun ProxyCommandSender.sendMessage(level: Level, message: String, vararg args: Any, ctx: PluginContext) {
    sendMessage(asQualifyText(level, message, *args, ctx = ctx))
}

@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.asLangText(level: Level, node: String, vararg args: Any): String {
    return asLangText(level, node, *args, ctx = TabooLib.callerContext())
}

fun ProxyCommandSender.asLangText(level: Level, node: String, vararg args: Any, ctx: PluginContext): String {
    return asQualifyText(level, asLangText(node, *args, ctx = ctx), ctx = ctx)
}

@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.asLangTextList(level: Level, node: String, vararg args: Any): List<String> {
    return asLangTextList(level, node, *args, ctx = TabooLib.callerContext())
}

fun ProxyCommandSender.asLangTextList(level: Level, node: String, vararg args: Any, ctx: PluginContext): List<String> {
    return asLangTextList(node, *args, ctx = ctx).map { asQualifyText(level, it, *args, ctx = ctx) }
}

@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.asQualifyText(level: Level, message: String, vararg args: Any): String {
    return asQualifyText(level, message, *args, ctx = TabooLib.callerContext())
}

fun ProxyCommandSender.asQualifyText(level: Level, message: String, vararg args: Any, ctx: PluginContext): String {
    val prefix = asLangTextOrNull("prefix-${level.name.lowercase()}", ctx = ctx)
        ?: asLangTextOrNull("prefix", ctx = ctx)
        ?: "§c[${ctx.pluginId}]"
    return "$prefix§r $message".replaceWithOrder(*args).colored()
}

enum class Level {

    INFO, WARN, ERROR;
}
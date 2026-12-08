package taboolib.module.lang

import taboolib.common.TabooLib
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.ProxyPlayer
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext

/**
 * 向命令发送者发送语言节点对应的消息
 *
 * @param node 语言节点
 * @param args 参数
 */
@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.sendLang(node: String, vararg args: Any) {
    sendLang(node, *args, ctx = TabooLib.callerContext())
}

fun ProxyCommandSender.sendLang(node: String, vararg args: Any, ctx: PluginContext) {
    val type = getLocaleNode(node, ctx)
    if (type != null) {
        val prev = ScopedContext.push(ctx)
        try {
            type.send(this, *args)
        } finally {
            ScopedContext.pop(prev)
        }
    } else {
        sendMessage("{$node}")
    }
}

/**
 * 获取语言节点对应的文本
 *
 * @param node 语言节点
 * @param args 参数
 * @return 文本内容，若节点不存在则返回 "{$node}"
 */
@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.asLangText(node: String, vararg args: Any): String {
    return asLangText(node, *args, ctx = TabooLib.callerContext())
}

fun ProxyCommandSender.asLangText(node: String, vararg args: Any, ctx: PluginContext): String {
    return asLangTextOrNull(node, *args, ctx = ctx) ?: "{$node}"
}

/**
 * 获取语言节点对应的文本
 *
 * @param node 语言节点
 * @param args 参数
 * @return 文本内容，若节点不存在则返回 null
 */
@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.asLangTextOrNull(node: String, vararg args: Any): String? {
    return asLangTextOrNull(node, *args, ctx = TabooLib.callerContext())
}

fun ProxyCommandSender.asLangTextOrNull(node: String, vararg args: Any, ctx: PluginContext): String? {
    val type = getLocaleNode(node, ctx) as? TypeText ?: return null
    val prev = ScopedContext.push(ctx)
    return try {
        type.asText(this, *args)
    } finally {
        ScopedContext.pop(prev)
    }
}

/**
 * 获取语言节点对应的文本列表
 *
 * @param node 语言节点
 * @param args 参数
 * @return 文本列表
 */
@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.asLangTextList(node: String, vararg args: Any): List<String> {
    return asLangTextList(node, *args, ctx = TabooLib.callerContext())
}

fun ProxyCommandSender.asLangTextList(node: String, vararg args: Any, ctx: PluginContext): List<String> {
    val type = getLocaleNode(node, ctx) ?: return listOf("{$node}")
    val prev = ScopedContext.push(ctx)
    return try {
        when (type) {
            is TypeText -> {
                val text = type.asText(this, *args)
                if (text != null) listOf(text) else emptyList()
            }
            is TypeList -> {
                type.asTextList(this, *args)
            }
            else -> {
                listOf("{$node}")
            }
        }
    } finally {
        ScopedContext.pop(prev)
    }
}

private fun ProxyCommandSender.getLocaleNode(node: String, ctx: PluginContext): Type? {
    val file = getLocaleFile(ctx) ?: return null
    val state = Language.stateFor(ctx)
    return file.nodes[node] ?: state.languageFile[state.default]?.nodes?.get(node)
}

/**
 * 获取命令发送者的语言设置
 *
 * @return 语言代码
 */
@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.getLocale(): String {
    return getLocale(TabooLib.callerContext())
}

fun ProxyCommandSender.getLocale(ctx: PluginContext): String {
    return if (this is ProxyPlayer) Language.getLocale(this, ctx) else Language.getLocale(ctx)
}

/**
 * 获取命令发送者对应的语言文件
 *
 * @return 语言文件，若不存在则返回默认语言文件或第一个可用的语言文件
 */
@Suppress("NOTHING_TO_INLINE")
inline fun ProxyCommandSender.getLocaleFile(): LanguageFile? {
    return getLocaleFile(TabooLib.callerContext())
}

fun ProxyCommandSender.getLocaleFile(ctx: PluginContext): LanguageFile? {
    val locale = getLocale(ctx)
    val state = Language.stateFor(ctx)
    return state.languageFile.entries.firstOrNull { it.key.equals(locale, true) }?.value
        ?: state.languageFile[state.default]
        ?: state.languageFile.values.firstOrNull()
}

/**
 * 注册语言
 *
 * @param code 语言代码
 */
@Suppress("NOTHING_TO_INLINE")
inline fun registerLanguage(vararg code: String) {
    Language.addLanguage(*code, ctx = TabooLib.callerContext())
}
package taboolib.module.lang.inline

import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import taboolib.library.configuration.ConfigurationSection
import taboolib.module.configuration.util.getStringColored
import taboolib.module.configuration.util.getStringListColored

/**
 * 内嵌语言文件，配合 Configuration 使用。
 * ```yaml
 * lodya_leather_2
 *   lore:
 *     # @lang:lodya_leather_2_name
 *     display: 洛迪亚外套
 *     # @lang:lodya_leather_2_lore
 *     description: |-
 *       城中常见的装扮，
 *       可以在商店中购买。
 * ```
 * 通过注释的形式内嵌翻译键，同时定义默认值。
 *
 * ```kotlin
 * val display = section.getTranslatedString("lore.display")?.get(player)
 * ```
 */
@Suppress("NOTHING_TO_INLINE")
inline fun ConfigurationSection.getTranslatedString(path: String): TranslatedString? {
    return getTranslatedString(path, TabooLib.callerContextOrNull())
}

fun ConfigurationSection.getTranslatedString(path: String, ownerCtx: PluginContext?): TranslatedString? {
    val node = getLanguageNode(path)
    val defaultValue = getStringColored(path) ?: return null
    return if (node != null) TranslatedString(node, defaultValue, ownerCtx) else TranslatedString.of(defaultValue)
}

@Suppress("NOTHING_TO_INLINE")
inline fun ConfigurationSection.getTranslatedString(path: String, def: String): TranslatedString {
    return getTranslatedString(path, def, TabooLib.callerContextOrNull())
}

fun ConfigurationSection.getTranslatedString(path: String, def: String, ownerCtx: PluginContext?): TranslatedString {
    val node = getLanguageNode(path)
    val defaultValue = getStringColored(path) ?: def
    return if (node != null) TranslatedString(node, defaultValue, ownerCtx) else TranslatedString.of(defaultValue)
}

@Suppress("NOTHING_TO_INLINE")
inline fun ConfigurationSection.getTranslatedStringList(path: String): TranslatedStringList {
    return getTranslatedStringList(path, TabooLib.callerContextOrNull())
}

fun ConfigurationSection.getTranslatedStringList(path: String, ownerCtx: PluginContext?): TranslatedStringList {
    val node = getLanguageNode(path)
    val defaultValue = if (isList(path)) getStringListColored(path) else getStringColored(path)?.lines() ?: emptyList()
    return if (node != null) TranslatedStringList(node, defaultValue, ownerCtx) else TranslatedStringList.of(defaultValue)
}

fun ConfigurationSection.getLanguageNode(path: String): String? {
    val comments = getComments(path)
    for (comment in comments) {
        val line = comment.trim()
        if (line.startsWith("@lang:")) {
            return line.substring(6)
        }
    }
    return null
}
package taboolib.module.lang.inline

import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import taboolib.common5.eqic
import taboolib.module.lang.Language
import taboolib.module.lang.TypeText

/**
 * Codex
 * taboolib.module.lang.inline.TranslatedString
 *
 * @author 坏黑
 * @since 2024/6/15 20:47
 */
open class TranslatedString @JvmOverloads constructor(
    node: String,
    default: String,
    protected val ownerCtx: PluginContext? = TabooLib.activeContextOrNull(),
) : Translated<String>(node, default) {

    override fun get(locale: String): String {
        val ctx = ownerCtx ?: TabooLib.activeContextOrNull()
        if (ctx == null || ctx.isClosed) {
            return default
        }
        val state = Language.stateFor(ctx)
        val type = state.languageCodeTransfer[locale.lowercase()] ?: locale
        val file = state.languageFile.entries.firstOrNull { it.key.eqic(type) }?.value
            ?: state.languageFile[state.default]
            ?: state.languageFile.values.firstOrNull()
            ?: return default
        val langNode = (file.nodes[node] ?: state.languageFile[state.default]?.nodes?.get(node)) as? TypeText ?: return default
        return langNode.text ?: default
    }

    companion object {

        fun of(value: String): TranslatedString {
            return object : TranslatedString("", value, null) {
                override fun get(locale: String): String {
                    return value
                }
            }
        }
    }
}
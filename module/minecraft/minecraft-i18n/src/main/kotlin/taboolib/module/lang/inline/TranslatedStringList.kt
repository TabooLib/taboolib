package taboolib.module.lang.inline

import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import taboolib.common5.eqic
import taboolib.module.lang.Language
import taboolib.module.lang.TypeList
import taboolib.module.lang.TypeText

/**
 * Codex
 * taboolib.module.lang.inline.TranslatedStringList
 *
 * @author 坏黑
 * @since 2024/6/15 20:47
 */
open class TranslatedStringList @JvmOverloads constructor(
    node: String,
    default: List<String>,
    protected val ownerCtx: PluginContext? = TabooLib.activeContextOrNull(),
) : Translated<List<String>>(node, default) {

    override fun get(locale: String): List<String> {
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
        return when (val langNode = file.nodes[node] ?: state.languageFile[state.default]?.nodes?.get(node)) {
            is TypeText -> langNode.text?.let { listOf(it) } ?: default
            is TypeList -> langNode.list.filterIsInstance<TypeText>().map { it.text ?: "" }
            else -> default
        }
    }

    companion object {

        fun of(value: List<String>): TranslatedStringList {
            return object : TranslatedStringList("", value, null) {
                override fun get(locale: String): List<String> {
                    return value
                }
            }
        }
    }
}
package taboolib.module.kether

import taboolib.common.platform.ProxyCommandSender
import taboolib.module.lang.TextTransfer

/**
 * TabooLib
 * taboolib.module.lang.TransferKether
 *
 * @author sky
 * @since 2021/6/20 11:08 下午
 */
object KetherTransfer : TextTransfer {

    val cacheMap: KetherShell.Cache
        get() = Kether.currentState().transferCacheMap

    val namespace: MutableList<String>
        get() = Kether.currentState().transferNamespace

    override fun translate(sender: ProxyCommandSender, source: String, vararg args: Any): String {
        if (source.contains("{{")) {
            val options = ScriptOptions.builder()
                .cache(cacheMap)
                .sender(sender)
                .namespace(namespace)
                .context { args.forEachIndexed { index, any -> set("arg$index", any) } }
                .build()
            return KetherFunction.parse(source, options)
        }
        return source
    }
}
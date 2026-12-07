package taboolib.module.kether

import taboolib.common.platform.ProxyCommandSender
import taboolib.common.util.VariableReader

/**
 * your health {{player health}}, your name {{player name}}
 */
object KetherFunction {

    val reader = VariableReader()

    fun parse(input: List<String>, options: ScriptOptions = ScriptOptions()): List<String> {
        return input.map { parse(it, options) }
    }

    fun parse(input: String, options: ScriptOptions = ScriptOptions()): String {
        fun process(): String {
            val evalOptions = if (options.sandbox) {
                ScriptOptions(
                    useCache = options.useCache,
                    namespace = options.namespace,
                    cache = options.cache,
                    sender = options.sender,
                    sandbox = false,
                    detailError = options.detailError,
                    context = options.context
                ).apply { vars.map.putAll(options.vars.map) }
            } else {
                options
            }
            return reader.replaceNested(input) {
                KetherShell.eval(this, evalOptions).getNow(null).toString()
            }
        }
        return if (options.sandbox) runKether(detailError = options.detailError) { process() } ?: "ERROR" else process()
    }

    @Deprecated(
        "use parse(input: String, options: ScriptOptions = ScriptOptions()) instead", ReplaceWith(
            "parse(input, ScriptOptions.builder().namespace(namespace).sender(sender).build())",
            "taboolib.module.kether.KetherFunction.parse"
        )
    )
    fun parse(
        input: List<String>,
        cacheScript: Boolean = true,
        namespace: List<String> = emptyList(),
        cache: KetherShell.Cache = KetherShell.mainCache,
        sender: ProxyCommandSender? = null,
        vars: KetherShell.VariableMap? = null,
        context: ScriptContext.() -> Unit = {},
    ): List<String> {
        return input.map { parse(it, cacheScript, namespace, cache, sender, vars, context) }
    }

    @Deprecated(
        "use parse(input: String, options: ScriptOptions = ScriptOptions()) instead", ReplaceWith(
            "parse(input, ScriptOptions.builder().namespace(namespace).sender(sender).build())",
            "taboolib.module.kether.KetherFunction.parse"
        )
    )
    fun parse(
        input: String,
        cacheScript: Boolean = true,
        namespace: List<String> = emptyList(),
        cache: KetherShell.Cache = KetherShell.mainCache,
        sender: ProxyCommandSender? = null,
        vars: KetherShell.VariableMap? = null,
        context: ScriptContext.() -> Unit = {},
    ): String {
        val options = ScriptOptions(
            useCache = cacheScript,
            namespace = namespace,
            cache = cache,
            sender = sender,
            context = context
        ).apply {
            if (vars != null) {
                this.vars.map.putAll(vars.map)
            }
        }
        return parse(input, options)
    }
}
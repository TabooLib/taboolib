package taboolib.module.kether

import taboolib.common.TabooLib
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.runtime.PluginContext
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

object KetherShell {

    val mainCache: Cache
        get() = Kether.currentState().mainCache

    fun eval(source: List<String>, options: ScriptOptions = ScriptOptions()): CompletableFuture<Any?> {
        return eval(source.joinToString("\n"), options)
    }

    fun eval(source: String, options: ScriptOptions = ScriptOptions()): CompletableFuture<Any?> {
        fun process(): CompletableFuture<Any?> {
            val s = if (source.startsWith("def ")) source else "def main = { $source }"
            val cacheKey = if (options.namespace.isEmpty()) s else "${options.namespace.joinToString(",")}\u0000$s"
            val activeCtx = TabooLib.activeContextOrNull()
            val effectiveCache = if (options.cache === Kether.fallbackState.mainCache && activeCtx != null) {
                Kether.stateFor(activeCtx).mainCache
            } else {
                options.cache
            }
            val script = if (options.useCache && effectiveCache.allowWrite) {
                val cached = effectiveCache.scriptMap[cacheKey]
                val deps = effectiveCache.dependenciesMap[cacheKey]
                if (cached != null && (deps == null || deps.none { it.isClosed })) {
                    cached
                } else {
                    if (cached != null) {
                        effectiveCache.scriptMap.remove(cacheKey, cached)
                        effectiveCache.dependenciesMap.remove(cacheKey, deps)
                    }
                    effectiveCache.scriptMap.computeIfAbsent(cacheKey) {
                        val capturedDeps = Collections.newSetFromMap(IdentityHashMap<PluginContext, Boolean>())
                        val parsed = Kether.trackParsingDependencies(capturedDeps) {
                            s.parseKetherScript(options.namespace)
                        }
                        if (capturedDeps.isNotEmpty()) {
                            effectiveCache.dependenciesMap[cacheKey] = capturedDeps
                        } else {
                            effectiveCache.dependenciesMap.remove(cacheKey)
                        }
                        parsed
                    }
                }
            } else {
                s.parseKetherScript(options.namespace)
            }
            return ScriptContext.create(script).also {
                val sender = options.sender
                if (sender != null) {
                    it.sender = sender
                }
                options.vars.map.forEach { (k, v) -> it.rootFrame().variables()[k] = v }
                options.context(it)
            }.runActions()
        }
        return if (options.sandbox) runKether(detailError = options.detailError) { process() } ?: CompletableFuture.completedFuture(null) else process()
    }

    @Deprecated(
        "use eval(source: String, options: ScriptOptions = ScriptOptions()) instead", ReplaceWith(
            "eval(source, ScriptOptions.builder().namespace(namespace).sender(sender).build())",
            "taboolib.module.kether.KetherShell.eval"
        )
    )
    fun eval(
        source: List<String>,
        cacheScript: Boolean = true,
        namespace: List<String> = emptyList(),
        cache: Cache = mainCache,
        sender: ProxyCommandSender? = null,
        vars: VariableMap? = null,
        context: ScriptContext.() -> Unit = {},
    ): CompletableFuture<Any?> {
        return eval(source.joinToString("\n"), cacheScript, namespace, cache, sender, vars, context)
    }

    @Deprecated(
        "use eval(source: String, options: ScriptOptions = ScriptOptions()) instead", ReplaceWith(
            "eval(source, ScriptOptions.builder().namespace(namespace).sender(sender).build())",
            "taboolib.module.kether.KetherShell.eval"
        )
    )
    fun eval(
        source: String,
        cacheScript: Boolean = true,
        namespace: List<String> = emptyList(),
        cache: Cache = mainCache,
        sender: ProxyCommandSender? = null,
        vars: VariableMap? = null,
        context: ScriptContext.() -> Unit = {},
    ): CompletableFuture<Any?> {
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
        return eval(source, options)
    }

    /** 临时变量容器 */
    class VariableMap(map: Map<String, Any?>) {

        val map = map.toMutableMap()

        constructor(vararg map: Pair<String, Any?>) : this(map.toMap())
    }

    /** 脚本缓存容器 */
    class Cache internal constructor(internal val allowWrite: Boolean) {

        constructor() : this(true)

        val scriptMap = ConcurrentHashMap<String, Script>()
        internal val dependenciesMap = ConcurrentHashMap<String, Set<PluginContext>>()

        init {
            if (allowWrite) {
                Kether.registerCache(this)
            }
        }

        internal fun evictClosed(closedCtx: PluginContext) {
            dependenciesMap.entries.removeIf { (key, deps) ->
                if (closedCtx in deps) {
                    scriptMap.remove(key)
                    true
                } else {
                    false
                }
            }
        }

        internal fun clear() {
            scriptMap.clear()
            dependenciesMap.clear()
        }
    }
}
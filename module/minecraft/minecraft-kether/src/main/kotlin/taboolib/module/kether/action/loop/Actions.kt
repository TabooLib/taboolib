package taboolib.module.kether.action.loop

import taboolib.library.kether.ParsedAction
import taboolib.module.kether.*
import java.util.concurrent.CompletableFuture

internal object Actions {

    @KetherParser(["break"])
    fun actionBreak() = scriptParser {
        actionNow {
            script().breakLoop = true
            null
        }
    }

    internal fun <R> runLoopEach(
        frame: ScriptFrame,
        key: String,
        values: ParsedAction<*>,
        action: ParsedAction<*>,
        resultSupplier: () -> R,
        onStep: (Any?) -> Unit = {},
    ): CompletableFuture<R> {
        val future = CompletableFuture<R>()
        fun cleanupVars() {
            frame.variables().also { v ->
                v.remove(key)
                v.remove("$key-key")
                v.remove("$key-value")
            }
        }
        frame.newFrame(values).run<Any?>().thenApply { raw ->
            val items: List<Any?> = when (raw) {
                is Collection<*> -> raw.toList()
                is Array<*> -> raw.toList()
                is Map<*, *> -> raw.entries.toList()
                else -> listOf(raw)
            }
            fun process(cur: Int) {
                if (cur < items.size) {
                    val el = items[cur]
                    if (el is Map.Entry<*, *>) {
                        frame.variables()["$key-key"] = el.key
                        frame.variables()["$key-value"] = el.value
                    }
                    frame.variables()[key] = el
                    frame.newFrame(action).run<Any?>().thenApply { stepResult ->
                        onStep(stepResult)
                        if (frame.script().breakLoop) {
                            frame.script().breakLoop = false
                            cleanupVars()
                            future.complete(resultSupplier())
                        } else {
                            process(cur + 1)
                        }
                    }.except { future.complete(resultSupplier()) }
                } else {
                    cleanupVars()
                    future.complete(resultSupplier())
                }
            }
            process(0)
        }.except { future.complete(resultSupplier()) }
        return future
    }
}
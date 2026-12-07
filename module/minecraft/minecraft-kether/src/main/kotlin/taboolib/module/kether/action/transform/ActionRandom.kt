package taboolib.module.kether.action.transform

import taboolib.common.util.random
import taboolib.common5.Coerce
import taboolib.library.kether.ParsedAction
import taboolib.module.kether.*
import java.util.concurrent.CompletableFuture
import kotlin.random.Random

/**
 * TabooLibKotlin
 * taboolib.module.kether.action.transform.ActionRandom
 *
 * @author sky
 * @since 2021/1/30 9:26 下午
 */
internal class ActionRandom(val from: ParsedAction<*>, val to: ParsedAction<*>, val action: ParsedAction<*>? = null) : ScriptAction<Any?>() {

    override fun run(frame: ScriptFrame): CompletableFuture<Any?> {
        val future = CompletableFuture<Any?>()
        if (action == null) {
            frame.run(from).str { from ->
                frame.run(to).str { to ->
                    if (from.isInt() && to.isInt()) {
                        future.complete(random(Coerce.toInteger(from), Coerce.toInteger(to)))
                    } else {
                        future.complete(random(Coerce.toDouble(from), Coerce.toDouble(to)))
                    }
                }.whenComplete { _, err -> if (err != null) future.completeExceptionally(err) }
            }.whenComplete { _, err -> if (err != null) future.completeExceptionally(err) }
        } else {
            frame.run(action).whenComplete { value, err ->
                if (err != null) {
                    future.completeExceptionally(err)
                    return@whenComplete
                }
                try {
                    when (value) {
                        is Collection<*> -> randomNullable(future, value.toList())
                        is Array<*> -> randomNullable(future, value.toList())
                        else -> {
                            future.complete(if (value?.isInt() == true) random(Coerce.toInteger(value)) else random(0.0, Coerce.toDouble(value)))
                        }
                    }
                } catch (ex: Throwable) {
                    future.completeExceptionally(ex)
                }
            }
        }
        return future
    }

    fun random(future: CompletableFuture<Any?>, i: List<Any>) {
        randomNullable(future, i)
    }

    private fun randomNullable(future: CompletableFuture<Any?>, i: List<Any?>) {
        future.complete(if (i.isEmpty()) null else i[Random.nextInt(i.size)])
    }

    internal companion object {

        /**
         * random 1 to 10
         * random players
         * random range 1 to 10
         */
        @KetherParser(["random", "random2"])
        fun parser() = scriptParser {
            val from = it.nextParsedAction()
            try {
                it.mark()
                it.expect("to")
                val to = it.nextParsedAction()
                ActionRandom(from, to)
            } catch (ignored: Exception) {
                it.reset()
                ActionRandom(literalAction(0), literalAction(0), from)
            }
        }
    }
}
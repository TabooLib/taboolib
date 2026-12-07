package taboolib.module.kether.action.game

import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.MissingPluginContextException
import taboolib.common.runtime.ScopedContext
import taboolib.library.kether.ArgTypes
import taboolib.library.kether.ParsedAction
import taboolib.library.kether.QuestCloseException
import taboolib.module.kether.*
import java.util.*
import java.util.concurrent.CompletableFuture

/**
 * @author IzzelAliz
 */
class ActionPlayer(val name: String, val operator: PlayerOperator, val method: PlayerOperator.Method, val value: ParsedAction<*>?) : ScriptAction<Any?>() {

    override fun run(frame: ScriptFrame): CompletableFuture<Any?> {
        val viewer = frame.player()
        return if (value != null) {
            frame.run(value).thenCompose { v ->
                val ctx = frame.script().ownerContext ?: TabooLib.activeContextOrNull()
                    ?: return@thenCompose CompletableFuture<Any?>().apply {
                        completeExceptionally(MissingPluginContextException("ActionPlayer write requires an active PluginContext"))
                    }
                if (ctx.isClosed) {
                    return@thenCompose CompletableFuture<Any?>().apply {
                        completeExceptionally(QuestCloseException())
                    }
                }
                val invokeWriter = {
                    try {
                        operator.writer?.func?.invoke(viewer, method, v) ?: error("Player \"$name\" is not writable.")
                    } catch (ex: NoSuchMethodError) {
                        viewer.sendMessage("§cPlayer \"$name\" is not supported for this minecraft version (or platform).")
                    } catch (ex: NoSuchFieldError) {
                        viewer.sendMessage("§cPlayer \"$name\" is not supported for this minecraft version (or platform).")
                    }
                }
                val primary = PlatformFactory.getService<PlatformIO>(ctx).isPrimaryThread
                if (primary) {
                    ScopedContext.runWith(ctx) { invokeWriter() }
                    CompletableFuture.completedFuture(Unit)
                } else {
                    val future = CompletableFuture<Any?>()
                    submit(executor = {
                        if (ctx.isClosed) {
                            future.completeExceptionally(QuestCloseException())
                        } else {
                            ScopedContext.runWith(ctx) {
                                try {
                                    invokeWriter()
                                    future.complete(Unit)
                                } catch (ex: Throwable) {
                                    future.completeExceptionally(ex)
                                }
                            }
                        }
                    }, ctx = ctx)
                    future
                }
            }
        } else {
            CompletableFuture.completedFuture(operator.reader?.func?.invoke(viewer) ?: error("Player \"$name\" is not readable."))
        }
    }

    internal companion object {

        @KetherParser(["player"])
        fun parser() = scriptParser {
            it.mark()
            val tokens = arrayListOf(it.nextToken())
            val structure = Kether.registeredPlayerOperator.entries.firstOrNull { e ->
                val args = e.key.lowercase(Locale.getDefault()).split("_")
                var i = 0
                args.all { a ->
                    if (tokens.size < ++i) {
                        tokens.add(it.nextToken())
                    }
                    tokens[i - 1] == a
                }
            } ?: throw KetherError.NOT_PLAYER_OPERATOR.create(tokens.joinToString(" "))
            it.reset()
            // 恢复指针位置
            structure.key.split("_").forEach { _ -> it.nextToken() }
            it.mark()
            val method = if (it.hasNext()) {
                when (it.nextToken()) {
                    "to", "=" -> PlayerOperator.Method.MODIFY
                    "add", "increase", "+" -> PlayerOperator.Method.INCREASE
                    "sub", "decrease", "-" -> PlayerOperator.Method.DECREASE
                    else -> {
                        it.reset()
                        PlayerOperator.Method.NONE
                    }
                }
            } else {
                PlayerOperator.Method.NONE
            }
            if (method != PlayerOperator.Method.NONE) {
                if (method in structure.value.usable) {
                    ActionPlayer(structure.key, structure.value, method, it.next(ArgTypes.ACTION))
                } else {
                    error("Player \"${structure.key}\" is not supported for ${method.name.lowercase(Locale.getDefault())} method.")
                }
            } else {
                ActionPlayer(structure.key, structure.value, method, null)
            }
        }
    }
}
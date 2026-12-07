package taboolib.module.kether.action.game

import taboolib.common.platform.function.console
import taboolib.library.kether.ParsedAction
import taboolib.module.kether.*
import java.util.concurrent.CompletableFuture

/**
 * @author IzzelAliz
 */
class ActionCommand(val command: ParsedAction<*>, val type: Type) : ScriptAction<Void>() {

    enum class Type {

        PLAYER, OPERATOR, CONSOLE
    }

    override fun run(frame: ScriptFrame): CompletableFuture<Void> {
        return frame.run(command).thenAcceptAsync({
            val command = it.toString().trimIndent()
            when (type) {
                // 玩家
                Type.PLAYER -> {
                    val viewer = frame.player()
                    viewer.performCommand(command.replace("@sender", viewer.name))
                }
                // 管理员
                Type.OPERATOR -> {
                    val viewer = frame.player()
                    val isOp = viewer.isOp
                    viewer.isOp = true
                    try {
                        viewer.performCommand(command.replace("@sender", viewer.name))
                    } catch (ex: Throwable) {
                        ex.printStackTrace()
                    } finally {
                        viewer.isOp = isOp
                    }
                }
                // 控制台（不强依赖玩家 sender，若存在则顺带替换 @p）
                Type.CONSOLE -> {
                    val senderName = frame.script().sender?.name
                    val resolved = command.replace("@sender", "console").let { cmd ->
                        if (senderName != null) cmd.replace("@p", senderName) else cmd
                    }
                    console().performCommand(resolved)
                }
            }
        }, frame.context().executor)
    }

    internal companion object {

        @KetherParser(["command"])
        fun parser() = scriptParser {
            val command = it.nextParsedAction()
            it.mark()
            val by = try {
                it.expects("by", "with", "as")
                when (val type = it.nextToken()) {
                    "player" -> Type.PLAYER
                    "op", "operator" -> Type.OPERATOR
                    "console", "server" -> Type.CONSOLE
                    else -> throw KetherError.NOT_COMMAND_SENDER.create(type)
                }
            } catch (ignored: Exception) {
                it.reset()
                Type.PLAYER
            }
            ActionCommand(command, by)
        }
    }
}

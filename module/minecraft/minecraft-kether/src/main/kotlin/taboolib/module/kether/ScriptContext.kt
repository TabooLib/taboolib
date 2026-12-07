package taboolib.module.kether

import taboolib.common.TabooLib
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.function.adaptCommandSender
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.library.kether.AbstractQuestContext
import taboolib.library.kether.ExitStatus
import taboolib.library.kether.QuestCloseException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/**
 * Adyeshach
 * taboolib.module.ketherx.ScriptContext
 *
 * @author sky
 * @since 2021/1/20 10:39 上午
 */
open class ScriptContext(service: ScriptService, script: Script) : AbstractQuestContext<ScriptContext>(service, script, null) {

    internal val ownerContext: PluginContext? = TabooLib.activeContextOrNull()

    var id = "null"

    /** 脚本执行者 */
    var sender: ProxyCommandSender?
        get() = get<Any?>("@Sender")?.let { adaptCommandSender(it) }
        set(value) {
            this["@Sender"] = value?.origin
        }

    /** 是否跳出循环 */
    var breakLoop: Boolean
        get() = get<Boolean>("@BreakLoop") == true
        set(value) {
            this["@BreakLoop"] = value
        }

    /** 设置变量 */
    operator fun set(key: String, value: Any?) {
        rootFrame().variables().set(key, value)
    }

    /** 获取变量 */
    operator fun <T> get(key: String, def: T? = null): T? {
        return rootFrame().variables().get<T>(key).orElse(def)
    }

    override fun wrapContinuation(runnable: Runnable): Runnable {
        val ctx = ownerContext ?: return runnable
        return Runnable {
            if (ctx.isClosed) {
                if (!getExitStatus().isPresent) {
                    setExitStatus(ExitStatus.paused())
                }
                // 抛出 QuestCloseException 以便外层 Frame 的 whenComplete 立即 completeExceptionally，防止挂死
                throw QuestCloseException()
            }
            ScopedContext.runWith(ctx, runnable)
        }
    }

    override fun <V> wrapFuture(future: CompletableFuture<V>): CompletableFuture<V> {
        // 优先捕获调用方（如跨插件组合动作 B 等待插件 A 的异步参数）当前的活跃上下文，缺省再回退到脚本发起方 ownerContext
        val ctx = ScopedContext.currentOrNull() ?: ownerContext ?: return future
        if (future.isDone) return future
        val wrapped = CompletableFuture<V>()
        future.whenComplete { value, throwable ->
            if (ctx.isClosed) {
                wrapped.completeExceptionally(QuestCloseException())
                return@whenComplete
            }
            ScopedContext.runWith(ctx) {
                if (throwable != null) {
                    wrapped.completeExceptionally(throwable)
                } else {
                    wrapped.complete(value)
                }
            }
        }
        return wrapped
    }

    /** 创建脚本执行器 */
    override fun createExecutor(): Executor {
        return ScriptSchedulerExecutor.forContext(ownerContext)
    }

    companion object {

        fun create(script: Script, context: ScriptContext.() -> Unit = {}): ScriptContext {
            return ScriptContext(ScriptService, script).also(context)
        }
    }
}
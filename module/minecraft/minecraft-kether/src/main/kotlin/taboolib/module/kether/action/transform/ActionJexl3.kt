package taboolib.module.kether.action.transform

import org.apache.commons.jexl3.JexlBuilder
import org.apache.commons.jexl3.JexlEngine
import org.apache.commons.jexl3.MapContext
import taboolib.common.TabooLib
import taboolib.common.platform.function.console
import taboolib.common.runtime.ScopedContext
import taboolib.library.kether.QuestContext.Frame
import taboolib.module.kether.*

/**
 * TabooLib
 * taboolib.module.kether.action.transform.ActionJexl3
 *
 * @author 坏黑
 * @since 2022/9/3 16:03
 */
internal object ActionJexl3 {

    val jexl: JexlEngine
        get() {
            val ctx = TabooLib.activeContextOrNull()
            return if (ctx != null) {
                Kether.stateFor(ctx).getOrCreateJexl {
                    JexlBuilder().cache(256).apply {
                        ctx.pluginClassLoader?.let { loader(it) }
                    }.create()
                }
            } else {
                // 无上下文时不进入共享持久缓存，避免泄露插件类或跨插件串缓存
                JexlBuilder().cache(0).create()
            }
        }

    var autoContext: Boolean
        get() = Kether.currentState().jexlAutoContext
        set(value) {
            Kether.currentState().jexlAutoContext = value
        }

    /**
     * calc dynamic ""
     * calc ""
     */
    @KetherParser(["calc", "calculate"])
    fun actionCalc() = scriptParser {
        it.mark()
        try {
            it.expects("dynamic")
            val expression = it.nextParsedAction()
            actionTake { run(expression).str { exp -> jexlForFrame().createExpression(exp).evaluate(createMapContext()) } }
        } catch (ex: Throwable) {
            it.reset()
            val expression = jexl.createExpression(it.nextToken())
            actionNow { expression.evaluate(createMapContext()) }
        }
    }

    /**
     * invoke dynamic ""
     * invoke ""
     */
    @KetherParser(["invoke"])
    fun actionInvoke() = scriptParser {
        it.mark()
        try {
            it.expects("dynamic")
            val script = it.nextParsedAction()
            actionTake { run(script).str { exp -> jexlForFrame().createScript(exp).execute(createMapContext()) } }
        } catch (ex: Throwable) {
            it.reset()
            val script = jexl.createScript(it.nextToken())
            actionNow { script.execute(createMapContext()) }
        }
    }

    private fun Frame.jexlForFrame(): JexlEngine {
        val ctx = script().ownerContext ?: TabooLib.activeContextOrNull()
        return if (ctx != null) {
            Kether.stateFor(ctx).getOrCreateJexl {
                JexlBuilder().cache(256).apply {
                    ctx.pluginClassLoader?.let { loader(it) }
                }.create()
            }
        } else {
            jexl
        }
    }

    fun Frame.createMapContext(): MapContext {
        val context = MapContext(deepVars())
        val ctx = script().ownerContext ?: TabooLib.activeContextOrNull()
        val useAuto = if (ctx != null) Kether.stateFor(ctx).jexlAutoContext else autoContext
        if (useAuto) {
            context.set("script", script())
            context.set("sender", script().sender)
            context.set("console", if (ctx != null && !ctx.isClosed) ScopedContext.callWith(ctx) { console() } else console())
        }
        return context
    }
}
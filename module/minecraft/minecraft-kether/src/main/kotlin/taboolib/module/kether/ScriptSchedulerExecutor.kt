package taboolib.module.kether

import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.MissingPluginContextException
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.util.concurrent.Executor

object ScriptSchedulerExecutor : Executor {

    override fun execute(command: Runnable) {
        executeWithContext(TabooLib.activeContextOrNull(), command)
    }

    fun forContext(ownerContext: PluginContext?): Executor {
        return Executor { command ->
            executeWithContext(ownerContext ?: TabooLib.activeContextOrNull(), command)
        }
    }

    private fun executeWithContext(ctx: PluginContext?, command: Runnable) {
        if (ctx == null) {
            throw MissingPluginContextException("ScriptSchedulerExecutor.execute() requires an active PluginContext")
        }
        if (ctx.isClosed) {
            return
        }
        val primary = PlatformFactory.getService<PlatformIO>(ctx).isPrimaryThread
        if (primary) {
            ScopedContext.runWith(ctx, command)
        } else {
            submit(executor = {
                if (!ctx.isClosed) {
                    ScopedContext.runWith(ctx, command)
                }
            }, ctx = ctx)
        }
    }
}

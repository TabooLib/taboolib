package taboolib.expansion

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import taboolib.common.TabooLib
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor.PlatformTask
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class ScheduledRepeatChain<T>(
    override val block: Cancellable.() -> T,
    private val period: Long,
    private val now: Boolean,
    private val delay: Long,
    private val ownerCtx: PluginContext?,
    private val async: Boolean,
) : RepeatChainable<T> {

    override suspend fun execute(): T = suspendCancellableCoroutine { cont ->
        val ctx = ownerCtx ?: TabooLib.activeContextOrNull()
        if (ctx != null && ctx.isClosed) {
            cont.resumeWithException(CancellationException("PluginContext '${ctx.pluginId}' is closed"))
            return@suspendCancellableCoroutine
        }
        val cancellable = Cancellable()
        val finished = AtomicBoolean(false)
        val runner: PlatformTask.() -> Unit = {
            if (finished.get()) {
                cancel()
            } else if (ctx != null && ctx.isClosed) {
                cancel()
                if (finished.compareAndSet(false, true)) {
                    cont.resumeWithException(CancellationException("PluginContext '${ctx.pluginId}' is closed"))
                }
            } else {
                try {
                    val result = if (ctx != null) ScopedContext.callWith(ctx) { cancellable.call(block) } else cancellable.call(block)
                    if (cancellable.cancelled) {
                        cancel()
                        if (finished.compareAndSet(false, true)) {
                            cont.resume(result)
                        }
                    }
                } catch (t: Throwable) {
                    cancel()
                    if (finished.compareAndSet(false, true)) {
                        cont.resumeWithException(t)
                    }
                }
            }
        }
        val task = if (ctx != null) {
            submit(now = now, async = async, delay = delay, period = period, executor = runner, ctx = ctx)
        } else {
            submit(now = now, async = async, delay = delay, period = period, executor = runner)
        }
        cont.invokeOnCancellation {
            task.cancel()
        }
    }
}

package taboolib.expansion

import kotlinx.coroutines.*
import taboolib.common.TabooLib
import taboolib.common.platform.function.submit
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.expansion.DispatcherType.ASYNC
import taboolib.expansion.DispatcherType.SYNC
import taboolib.expansion.DurationType.MILLIS
import taboolib.expansion.DurationType.MINECRAFT_TICK
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

enum class DispatcherType {

    SYNC, ASYNC
}

enum class DurationType {

    MINECRAFT_TICK, MILLIS
}

object SyncDispatcher : CoroutineDispatcher() {

    private val dispatcher = ContextDispatcher(null, false)

    override fun dispatch(context: CoroutineContext, block: Runnable) = dispatcher.dispatch(context, block)
}

object AsyncDispatcher : CoroutineDispatcher() {

    private val dispatcher = ContextDispatcher(null, true)

    override fun dispatch(context: CoroutineContext, block: Runnable) = dispatcher.dispatch(context, block)
}

private val jobOwners = ConcurrentHashMap<Job, PluginContext>()

private fun ownerOf(context: CoroutineContext): PluginContext? {
    val job = context[Job] ?: return TabooLib.activeContextOrNull()
    jobOwners[job]?.let { return it }
    val ctx = TabooLib.activeContextOrNull() ?: return null
    jobOwners.putIfAbsent(job, ctx)?.let { return it }
    job.invokeOnCompletion { jobOwners.remove(job, ctx) }
    Chain.trackJob(ctx, job)
    return ctx
}

private class ContextDispatcher(private val ownerCtx: PluginContext?, private val async: Boolean) : CoroutineDispatcher() {

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        val ctx = ownerCtx ?: ownerOf(context)
        if (ctx != null) {
            if (ctx.isClosed) {
                context.cancel(CancellationException("PluginContext '${ctx.pluginId}' is closed"))
                Dispatchers.Default.dispatch(context, block)
                return
            }
            submit(async = async, executor = {
                if (ctx.isClosed) {
                    context.cancel(CancellationException("PluginContext '${ctx.pluginId}' is closed"))
                    block.run()
                } else {
                    ScopedContext.runWith(ctx) { block.run() }
                }
            }, ctx = ctx)
        } else {
            submit(async = async) { block.run() }
        }
    }
}

open class Chain<R> @JvmOverloads constructor(
    val chain: suspend Chain<R>.() -> R,
    internal val ownerCtx: PluginContext? = TabooLib.activeContextOrNull(),
) {

    private val syncDispatcher: CoroutineDispatcher = if (ownerCtx != null) ContextDispatcher(ownerCtx, false) else SyncDispatcher
    private val asyncDispatcher: CoroutineDispatcher = if (ownerCtx != null) ContextDispatcher(ownerCtx, true) else AsyncDispatcher

    suspend fun <T> async(block: () -> T): T {
        return withContext(asyncDispatcher) {
            block()
        }
    }

    suspend fun <T> sync(block: () -> T): T {
        return withContext(syncDispatcher) {
            block()
        }
    }

    suspend fun wait(value: Long, type: DurationType) {
        withContext(asyncDispatcher) {
            when (type) {
                // 50ms = 1 tick in Minecraft
                MINECRAFT_TICK -> delay(value * 50)
                MILLIS -> delay(value)
            }
        }
    }

    suspend fun <T> sync(period: Long, now: Boolean = false, delay: Long = 0L, block: Cancellable.() -> T): T {
        return withContext(syncDispatcher) {
            SynchronousRepeatChain(block, period, now, delay, ownerCtx).execute()
        }
    }

    suspend fun <T> async(period: Long, now: Boolean = false, delay: Long = 0L, block: Cancellable.() -> T): T {
        return withContext(asyncDispatcher) {
            AsynchronousRepeatChain(block, period, now, delay, ownerCtx).execute()
        }
    }

    fun run(type: DispatcherType): CompletableFuture<R> {
        val future = CompletableFuture<R>()
        val ctx = ownerCtx ?: TabooLib.activeContextOrNull()
        if (ctx != null && ctx.isClosed) {
            future.completeExceptionally(CancellationException("PluginContext '${ctx.pluginId}' is closed"))
            return future
        }
        val dispatcher = when (type) {
            SYNC -> syncDispatcher
            ASYNC -> asyncDispatcher
        }
        val job = CoroutineScope(dispatcher).launch {
            try {
                future.complete(chain(this@Chain))
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        if (ctx != null) {
            trackJob(ctx, job)
        }
        job.invokeOnCompletion { cause ->
            if (!future.isDone) {
                future.completeExceptionally(cause ?: CancellationException("Chain cancelled"))
            }
        }
        return future
    }

    internal companion object {

        private val ACTIVE_JOBS_KEY = ContextKey.of<MutableSet<Job>>("Chain.activeJobs")

        fun trackJob(ctx: PluginContext, job: Job) {
            val activeJobs = ctx.getOrPut(ACTIVE_JOBS_KEY) {
                val jobs = ConcurrentHashMap.newKeySet<Job>()
                ctx.registerCloseableOnce(ACTIVE_JOBS_KEY, AutoCloseable {
                    val cancelCause = CancellationException("PluginContext '${ctx.pluginId}' is closed")
                    jobs.toList().forEach { it.cancel(cancelCause) }
                    jobs.clear()
                })
                jobs
            }
            if (ctx.isClosed) {
                job.cancel(CancellationException("PluginContext '${ctx.pluginId}' is closed"))
                return
            }
            activeJobs.add(job)
            job.invokeOnCompletion { activeJobs.remove(job) }
        }
    }
}

@Suppress("NOTHING_TO_INLINE")
inline fun <R> chain(type: DispatcherType = ASYNC, noinline block: suspend Chain<R>.() -> R): CompletableFuture<R> {
    return Chain(block, TabooLib.callerContextOrNull()).run(type)
}

@Suppress("NOTHING_TO_INLINE")
inline fun <R> submitChain(type: DispatcherType = ASYNC, noinline block: suspend Chain<R>.() -> R): CompletableFuture<R> {
    return Chain(block, TabooLib.callerContextOrNull()).run(type)
}

package taboolib.module.kether

import com.google.common.collect.ImmutableMap
import com.google.common.collect.Multimap
import taboolib.common.TabooLib
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.replaceWithOrder
import taboolib.library.kether.QuestRegistry
import taboolib.library.kether.QuestService
import taboolib.library.kether.ServiceHolder
import taboolib.module.configuration.Configuration
import java.util.*
import java.util.concurrent.Callable
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * @author IzzelAliz
 */
object ScriptService : QuestService<ScriptContext> {

    init {
        ServiceHolder.setQuestServiceInstance(this)
    }

    private val syncExecutor = ScriptSchedulerExecutor
    private val rawAsyncExecutor: ScheduledExecutorService = Executors.newScheduledThreadPool(2) { task ->
        Thread(task, "TabooLib-Kether-Async").apply { isDaemon = true }
    }
    private val asyncExecutor: ScheduledExecutorService = ContextPropagatingScheduledExecutorService(rawAsyncExecutor)

    private class ContextPropagatingScheduledExecutorService(
        private val delegate: ScheduledExecutorService
    ) : ScheduledExecutorService {

        private fun wrap(command: Runnable): Runnable {
            val ctx = TabooLib.activeContextOrNull() ?: return command
            return Runnable {
                if (!ctx.isClosed) {
                    ScopedContext.runWith(ctx, command)
                }
            }
        }

        private fun <V> wrap(task: Callable<V>): Callable<V> {
            val ctx = TabooLib.activeContextOrNull() ?: return task
            return Callable {
                if (ctx.isClosed) {
                    throw taboolib.library.kether.QuestCloseException()
                }
                ScopedContext.callWith(ctx) { task.call() }
            }
        }

        override fun execute(command: Runnable) {
            delegate.execute(wrap(command))
        }

        override fun shutdown() {
            // 共享核守护线程池不接受单插件静默关闭；由核心生命周期统一托管
        }

        override fun shutdownNow(): List<Runnable> = emptyList()

        override fun isShutdown(): Boolean = delegate.isShutdown

        override fun isTerminated(): Boolean = delegate.isTerminated

        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = delegate.awaitTermination(timeout, unit)

        override fun <T> submit(task: Callable<T>): java.util.concurrent.Future<T> = delegate.submit(wrap(task))

        override fun <T> submit(task: Runnable, result: T): java.util.concurrent.Future<T> = delegate.submit(wrap(task), result)

        override fun submit(task: Runnable): java.util.concurrent.Future<*> = delegate.submit(wrap(task))

        override fun <T> invokeAll(tasks: Collection<Callable<T>>): List<java.util.concurrent.Future<T>> =
            delegate.invokeAll(tasks.map(::wrap))

        override fun <T> invokeAll(tasks: Collection<Callable<T>>, timeout: Long, unit: TimeUnit): List<java.util.concurrent.Future<T>> =
            delegate.invokeAll(tasks.map(::wrap), timeout, unit)

        override fun <T> invokeAny(tasks: Collection<Callable<T>>): T =
            delegate.invokeAny(tasks.map(::wrap))

        override fun <T> invokeAny(tasks: Collection<Callable<T>>, timeout: Long, unit: TimeUnit): T =
            delegate.invokeAny(tasks.map(::wrap), timeout, unit)

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            delegate.schedule(wrap(command), delay, unit)

        override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
            delegate.schedule(wrap(callable), delay, unit)

        override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> =
            delegate.scheduleAtFixedRate(wrap(command), initialDelay, period, unit)

        override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            delegate.scheduleWithFixedDelay(wrap(command), initialDelay, delay, unit)
    }

    val locale: Configuration
        get() = Kether.currentState().locale

    val mainspace: Workspace
        get() = Kether.currentState().mainspace

    override fun getRegistry(): QuestRegistry {
        return Kether.scriptRegistry
    }

    override fun getQuest(id: String): Optional<Script> {
        return Optional.ofNullable(mainspace.scripts[id])
    }

    override fun getQuestSettings(id: String): Map<String, Any?> {
        return Collections.unmodifiableMap(mainspace.scriptsSetting.getOrDefault(id, ImmutableMap.of()))
    }

    override fun getQuests(): Map<String, Script> {
        return Collections.unmodifiableMap(mainspace.scripts)
    }

    override fun getRunningQuests(): Multimap<String, ScriptContext> {
        return mainspace.runningScripts
    }

    override fun getRunningQuests(playerIdentifier: String): List<ScriptContext> {
        val running = mainspace.runningScripts
        return synchronized(running) {
            Collections.unmodifiableList(ArrayList(running[playerIdentifier]))
        }
    }

    override fun getExecutor(): Executor {
        return syncExecutor
    }

    override fun getAsyncExecutor(): ScheduledExecutorService {
        return asyncExecutor
    }

    override fun getLocalizedText(node: String, vararg params: Any): String {
        return runCatching {
            locale.getString(node, "{$node}")!!.replaceWithOrder(*params)
        }.getOrElse {
            "{$node}(${params.joinToString(", ")})"
        }
    }

    override fun startQuest(context: ScriptContext) {
        mainspace.runScript(UUID.randomUUID().toString(), context)
    }

    override fun terminateQuest(context: ScriptContext) {
        mainspace.terminateScript(context)
    }
}

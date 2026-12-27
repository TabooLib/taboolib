package taboolib.platform.bukkit

import org.bukkit.Bukkit
import org.bukkit.event.player.AsyncPlayerPreLoginEvent
import org.tabooproject.reflex.ClassMethod
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.inject.ClassVisitor
import taboolib.common.platform.Awake
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.pluginId
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.t
import java.util.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 一种在 Bukkit 插件环境下基于共享内核的并行初始化机制
 *
 * 正常情况下，插件的初始化是串行的，即插件 A 初始化完成后才会初始化插件 B
 * ```
 * A --> B --> C
 * ```
 *
 * 假如插件 B 在启动过程中创建任何数据库的连接，就会导致整个服务器的启动时间变长
 * 并且插件 C 可能并不需要等待 B 连上数据库才能开始启动
 *
 * 为了解决这个问题，我设想了 Parallel 工具，以提供一种并行列队，来实现 A 和 B 的并行初始化，而 C 仍然可以依赖 A 的数据：
 * ```
 * // 所有插件的初始化列队都必须在 INIT 时注册
 * // 注册一个名为 "task_a" 的任务，在 ENABLE 生命周期下执行，这个任务名必须在所有插件的所有任务中唯一
 * parallel(id = "task_a", runOn = LifeCycle.ENABLE) {
 *   // 加载插件数据
 * }
 *
 * // 注册一个名为匿名任务，立即执行
 * parallel {
 *   // 连接数据库
 * }
 *
 * // 注册一个匿名任务，依赖 "task_a"
 * parallel(dependOn = "task_a") {
 *   // 读取插件 A 的数据
 * }
 * ```
 *
 * 那么，原本的串行初始化就变成了并行初始化：
 * ```
 * A' --> C'
 * B'
 * ```
 *
 * 同时，为了解决并行数据加载完成之前，玩家提前进入服务器的问题
 * 由首个到达 ENABLE 阶段的插件注册登录拦截，负责在所有并行任务完成之前阻止玩家进入服务器
 *
 * 注意别引用到其他插件的 parallel 函数。
 * 这个工具仅适用于 Bukkit 插件环境，不适用于 BungeeCord 及其他环境。
 *
 * 还有一种 @Parallel 注解，可以直接使一个方法成为并行任务
 * ```
 * @Parallel
 * fun taskA() {
 *   // 加载插件数据
 * }
 * ```
 */
@Awake
@PlatformSide(Platform.BUKKIT)
object ParallelSystem : ClassVisitor(0) {

    override fun targetMethodAnnotations(): Set<String> {
        return setOf(Parallel::class.java.name)
    }

    private val LOCAL_TASKS_KEY = ContextKey.of<ConcurrentHashMap<String, Task>>("ParallelSystem.localTasks")
    private val threadId = AtomicInteger(0)

    inline val localTaskMap: ConcurrentHashMap<String, Task>
        get() = tasksFor(TabooLib.callerContext())

    val globalTaskMap: MutableMap<String, CompletableFuture<*>> = ConcurrentHashMap()

    val executorService: ExecutorService by lazy {
        val poolSize = runCatching { Bukkit.getPluginManager().plugins.size * 2 }.getOrDefault(4).coerceAtLeast(2)
        Executors.newFixedThreadPool(poolSize) { runnable ->
            Thread(runnable, "taboolib-parallel-${threadId.incrementAndGet()}").apply { isDaemon = true }
        }
    }

    fun tasksFor(ctx: PluginContext): ConcurrentHashMap<String, Task> {
        return ctx.getOrPut(LOCAL_TASKS_KEY) {
            val map = ConcurrentHashMap<String, Task>()
            ctx.registerCloseableOnce(LOCAL_TASKS_KEY) {
                for ((id, task) in map) {
                    globalTaskMap.remove(id, task.future)
                    if (!task.future.isDone) {
                        task.future.completeExceptionally(
                            CancellationException("Plugin '${ctx.pluginId}' unloaded before parallel task '$id' completed.")
                        )
                    }
                }
                map.clear()
            }
            map
        }
    }

    /**
     * 获取正在运行的并行任务
     */
    fun getRunningTask(): List<Map.Entry<String, CompletableFuture<*>>> {
        return globalTaskMap.entries.filter { !it.value.isDone }
    }

    @JvmOverloads
    fun registerTask(
        id: String,
        dependOn: List<String>,
        lifeCycle: LifeCycle,
        block: () -> Unit,
        ctx: PluginContext = TabooLib.activeContext(),
    ): CompletableFuture<Unit> {
        // 不允许在目标生命周期之后注册
        if (TabooLib.getCurrentLifeCycle(ctx) > lifeCycle) {
            error(
                """
                    并行任务必须在 ${lifeCycle.name} 或更早的生命周期下注册。
                    Parallel task must be registered in ${lifeCycle.name} or earlier life cycle.
                """.t()
            )
        }
        val task = Task(id, dependOn, lifeCycle, block, ctx)
        if (globalTaskMap.putIfAbsent(id, task.future) != null) {
            error(
                """
                    并行任务 ID 重复：$id
                    Parallel task ID duplicate: $id
                """.t()
            )
        }
        tasksFor(ctx)[id] = task
        return task.future
    }

    @JvmOverloads
    fun runTask(lifeCycle: LifeCycle, ctx: PluginContext = TabooLib.activeContext()) {
        // 仅提交当前插件尚未执行且匹配目标生命周期的任务
        val tasks = ctx.get(LOCAL_TASKS_KEY)?.values?.filter { it.lifeCycle == lifeCycle } ?: return
        tasks.forEach { task ->
            if (!task.executed.compareAndSet(false, true)) {
                return@forEach
            }
            if (task.dependOn.isEmpty()) {
                // 没有依赖的任务直接提交到线程池
                executorService.submit {
                    try {
                        ScopedContext.runWith(task.ownerContext) { task.block() }
                        task.future.complete(Unit)
                    } catch (e: Throwable) {
                        e.printStackTrace()
                        task.future.completeExceptionally(e)
                    }
                }
            } else {
                // 有依赖的任务，等待依赖完成后执行
                val dependencies = task.dependOn.map { dependTaskId ->
                    // 软依赖
                    if (dependTaskId.endsWith('?')) {
                        val id = dependTaskId.substring(0, dependTaskId.length - 1)
                        globalTaskMap[id] ?: CompletableFuture.completedFuture(null)
                    } else {
                        globalTaskMap[dependTaskId] ?: error(
                            """
                                并行任务 ${task.id} 的依赖不存在：$dependTaskId
                                Parallel task ${task.id} depends not found: $dependTaskId
                            """.t()
                        )
                    }
                }
                CompletableFuture.allOf(*dependencies.toTypedArray()).whenCompleteAsync({ _, ex ->
                    try {
                        if (ex != null) {
                            // 依赖存在异常，将当前任务标记为异常完成
                            task.future.completeExceptionally(ex)
                        } else {
                            // 依赖正常完成，执行任务逻辑
                            ScopedContext.runWith(task.ownerContext) { task.block() }
                            task.future.complete(Unit)
                        }
                    } catch (e: Throwable) {
                        task.future.completeExceptionally(e)
                    }
                }, executorService)
            }
        }
    }

    override fun visit(method: ClassMethod, owner: ReflexClass) {
        if (method.isAnnotationPresent(Parallel::class.java)) {
            val annotation = method.getAnnotation(Parallel::class.java)
            val id = annotation.property("id", "").ifEmpty { "anonymous_${UUID.randomUUID()}" }
            val dependOn = annotation.list<String>("dependOn")
            val runOn = annotation.enum("runOn", LifeCycle.ENABLE)
            val ctx = TabooLib.activeContext()
            registerTask(id, dependOn, runOn, {
                val obj = findInstance(owner)
                if (obj == null) {
                    method.invokeStatic()
                } else {
                    method.invoke(obj)
                }
            }, ctx)
        }
    }

    override fun getLifeCycle(): LifeCycle {
        return LifeCycle.INIT
    }

    @Awake(LifeCycle.INIT)
    private fun onLoad() {
        val ctx = TabooLib.activeContext()
        TabooLib.registerLifeCycleTask(LifeCycle.LOAD, 0, { runTask(LifeCycle.LOAD, ctx) }, ctx)
        TabooLib.registerLifeCycleTask(LifeCycle.ENABLE, 0, { runTask(LifeCycle.ENABLE, ctx) }, ctx)
        TabooLib.registerLifeCycleTask(LifeCycle.ACTIVE, 0, { runTask(LifeCycle.ACTIVE, ctx) }, ctx)
    }

    /** 在所有并行任务完成前拦截玩家进入（全服单份挂载，宿主热重载自动交接）。 */
    @KernelScoped
    @SubscribeEvent
    internal fun handlePreLogin(event: AsyncPlayerPreLoginEvent) {
        if (globalTaskMap.values.any { !it.isDone }) {
            event.disallow(
                AsyncPlayerPreLoginEvent.Result.KICK_OTHER, """
                    服务器正在启动。
                    Server is starting.
                """.t()
            )
        }
    }

    class Task(
        val id: String,
        val dependOn: List<String>,
        val lifeCycle: LifeCycle,
        val block: () -> Any?,
        val ownerContext: PluginContext = TabooLib.activeContext(),
    ) {

        // 回调
        val future = CompletableFuture<Unit>()

        // 是否已提交执行
        internal val executed = AtomicBoolean(false)

        val isExecuted: Boolean
            get() = executed.get()
    }
}

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class Parallel(val id: String = "", val dependOn: Array<String> = [], val runOn: LifeCycle = LifeCycle.ENABLE)

/**
 * 注册一个并行任务
 *
 * @param id 任务 ID，默认为随机 UUID
 * @param runOn 任务执行的生命周期，默认为 ENABLE
 * @param block 任务执行的代码块
 * @return 任务执行的 Future 对象
 */
fun parallel(id: String = "anonymous_${pluginId}_${UUID.randomUUID()}", runOn: LifeCycle = LifeCycle.ENABLE, block: () -> Unit): CompletableFuture<Unit> {
    return parallel(id, emptyList(), runOn, block)
}

/**
 * 注册一个带依赖的并行任务
 *
 * @param id 任务 ID，默认为随机 UUID
 * @param dependOn 依赖的任务 ID
 * @param runOn 任务执行的生命周期，默认为 ENABLE
 * @param block 任务执行的代码块
 * @return 任务执行的 Future 对象
 */
fun parallel(
    id: String = "anonymous_${pluginId}_${UUID.randomUUID()}",
    dependOn: String,
    runOn: LifeCycle = LifeCycle.ENABLE,
    block: () -> Unit
): CompletableFuture<Unit> {
    return parallel(id, listOf(dependOn), runOn, block)
}

/**
 * 注册一个带多个依赖的并行任务
 *
 * @param id 任务 ID，默认为随机 UUID
 * @param dependOn 依赖的任务 ID 列表
 * @param runOn 任务执行的生命周期，默认为 ENABLE
 * @param block 任务执行的代码块
 * @return 任务执行的 Future 对象
 */
fun parallel(
    id: String = "anonymous_${pluginId}_${UUID.randomUUID()}",
    dependOn: List<String>,
    runOn: LifeCycle = LifeCycle.ENABLE,
    block: () -> Unit
): CompletableFuture<Unit> {
    return ParallelSystem.registerTask(id, dependOn, runOn, block)
}
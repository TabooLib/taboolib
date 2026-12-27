package taboolib.common.function

import taboolib.common.TabooLib
import taboolib.common.platform.function.isPrimaryThread
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

abstract class DebounceFunction<K : Any>(
    val keyType: Class<K>,
    val delay: Long,
    val async: Boolean = false,
) {
    val futureMap = ConcurrentHashMap<K, PlatformExecutor.PlatformTask>()
    val tokenMap = ConcurrentHashMap<K, Any>()

    private val activeLock = Any()

    @Volatile
    private var ownerContext: PluginContext? = null

    @Volatile
    private var activeContext: PluginContext? = null

    init {
        bindOwnerContext(null)
    }

    protected fun bindOwnerContext(actionClass: Class<*>?) {
        if (ownerContext != null) {
            return
        }
        val resolved = ScopedContext.currentOrNull() ?: TabooLib.contextOfOrNull(actionClass) ?: return
        ownerContext = resolved
    }

    private fun trackActive(ctx: PluginContext, key: K, token: Any): Boolean {
        synchronized(activeLock) {
            if (ctx.isClosed || ctx.isStopped || tokenMap[key] !== token) {
                return false
            }
            val previous = activeContext
            if (previous != null && previous !== ctx) {
                previous.get(ACTIVE_KEY)?.remove(this)
            }
            val activeSet = activeSetOf(ctx)
            // 仅在存在挂起任务期间由 activeSet 强持有，任务结束或清空后立刻摘除，避免短生命周期对象被 PluginContext 钉死。
            activeSet.add(this)
            activeContext = ctx
            if (ctx.isClosed) {
                activeSet.remove(this)
                activeContext = null
                return false
            }
            return true
        }
    }

    private fun untrackIfIdle() {
        synchronized(activeLock) {
            if (tokenMap.isEmpty() && futureMap.isEmpty()) {
                val ctx = activeContext ?: return
                ctx.get(ACTIVE_KEY)?.remove(this)
                activeContext = null
            }
        }
    }

    /**
     * 移除指定键的防抖任务
     * @param key 要移除的防抖任务的键
     */
    open fun removeKey(key: Any) {
        tokenMap.remove(key)
        futureMap.remove(key)?.cancel()
        untrackIfIdle()
    }

    /**
     * 清除所有防抖任务
     * 取消所有正在执行的任务并清空任务映射表
     */
    open fun clearAll() {
        tokenMap.clear()
        futureMap.values.forEach { it.cancel() }
        futureMap.clear()
        untrackIfIdle()
    }

    protected fun scheduleDebounced(key: K, delay: Long, block: () -> Unit) {
        val ctx = ownerContext ?: TabooLib.contextOfOrNull(block.javaClass)
        if (ctx != null && (ctx.isClosed || ctx.isStopped)) {
            return
        }
        val token = Any()
        tokenMap[key] = token
        if (ctx != null && !trackActive(ctx, key, token)) {
            tokenMap.remove(key, token)
            untrackIfIdle()
            return
        }
        val runner: PlatformExecutor.PlatformTask.() -> Unit = {
            try {
                if (tokenMap[key] === token && (ctx == null || (!ctx.isClosed && !ctx.isStopped))) {
                    if (ctx != null) {
                        ScopedContext.runWith(ctx) { block() }
                    } else {
                        block()
                    }
                }
            } finally {
                // 不依赖回调接收者 this 与 submit 返回句柄的引用相等性（Bukkit/Bungee/Velocity 会返回包装句柄），统一按 generation token 原子清理
                synchronized(activeLock) {
                    if (tokenMap.remove(key, token)) {
                        futureMap.remove(key)
                    }
                }
                untrackIfIdle()
            }
        }
        val future = try {
            if (ctx != null) {
                submit(async = async, delay = delay / 50, ctx = ctx, executor = runner)
            } else {
                submit(async = async, delay = delay / 50, executor = runner)
            }
        } catch (ex: Throwable) {
            synchronized(activeLock) {
                tokenMap.remove(key, token)
            }
            untrackIfIdle()
            throw ex
        }
        var displaced: PlatformExecutor.PlatformTask? = null
        var selfRejected = false
        synchronized(activeLock) {
            if (tokenMap[key] === token) {
                displaced = futureMap.put(key, future)
            } else {
                selfRejected = true
            }
        }
        displaced?.cancel()
        if (selfRejected) {
            future.cancel()
            untrackIfIdle()
        }
    }

    /**
     * 无键防抖函数类
     *
     * @param delay 延迟执行的时间（毫秒）
     * @param async 是否异步执行，默认为 false
     * @param action 要执行的操作，接收一个类型为 K 的参数
     */
    class Singleton(
        delay: Long,
        async: Boolean = false,
        val action: () -> Unit,
    ) : DebounceFunction<Unit>(Unit::class.java, delay, async) {

        init {
            bindOwnerContext(action.javaClass)
        }

        var task: PlatformExecutor.PlatformTask?
            get() = futureMap[Unit]
            set(value) {
                if (value == null) {
                    futureMap.remove(Unit)
                } else {
                    futureMap[Unit] = value
                }
            }

        /**
         * 调用防抖函数
         * @param delay 延迟时间（毫秒），默认使用构造时设定的延迟时间
         */
        operator fun invoke(delay: Long = this.delay) {
            scheduleDebounced(Unit, delay, action)
        }
    }

    /**
     * 简单防抖函数类
     *
     * @param K 防抖函数键的类型
     * @param keyType 键类型的 Class 对象
     * @param delay 延迟执行的时间（毫秒）
     * @param async 是否异步执行，默认为 false
     * @param action 要执行的操作，接收一个类型为 K 的参数
     */
    class Simple<K : Any>(
        keyType: Class<K>,
        delay: Long,
        async: Boolean = false,
        val action: (K) -> Unit,
    ) : DebounceFunction<K>(keyType, delay, async) {

        init {
            bindOwnerContext(action.javaClass)
            if (isGlobalType(keyType)) {
                addDebounceFunction(this)
            }
        }

        /**
         * 调用防抖函数
         *
         * @param key 防抖函数的键，用于标识不同的调用对象
         * @param delay 延迟时间（毫秒），默认使用构造时设定的延迟时间
         */
        operator fun invoke(key: K, delay: Long = this.delay) {
            scheduleDebounced(key, delay) { action(key) }
        }
    }

    /**
     * 带参数的防抖函数类
     *
     * @param K 防抖函数键的类型
     * @param T 参数的类型
     * @param keyType 键类型的 Class 对象
     * @param delay 延迟执行的时间（毫秒）
     * @param async 是否异步执行，默认为 false
     * @param action 要执行的操作，接收一个类型为 K 的键和一个类型为 T 的参数
     */
    class Parameterized<K : Any, T>(
        keyType: Class<K>,
        delay: Long,
        async: Boolean = false,
        val action: (K, T) -> Unit,
    ) : DebounceFunction<K>(keyType, delay, async) {

        init {
            bindOwnerContext(action.javaClass)
            if (isGlobalType(keyType)) {
                addDebounceFunction(this)
            }
        }

        /**
         * 调用带参数的防抖函数
         *
         * @param key 防抖函数的键，用于标识不同的调用对象
         * @param param 传递给执行函数的参数
         * @param delay 延迟时间（毫秒），默认使用构造时设定的延迟时间
         */
        operator fun invoke(key: K, param: T, delay: Long = this.delay) {
            scheduleDebounced(key, delay) { action(key, param) }
        }
    }

    companion object {

        private val ACTIVE_KEY = ContextKey.of<MutableSet<DebounceFunction<*>>>("DebounceFunction.active")

        private val ACTIVE_CLEANUP_KEY = ContextKey.of<Boolean>("DebounceFunction.activeCleanup")

        private val registry = ScopedWeakRegistry<DebounceFunction<*>>("DebounceFunction.globalCleanup") {
            it.clearAll()
        }

        /**
         * 当前仍存活的全局键类型防抖函数快照；底层由 [ScopedWeakRegistry] 弱引用持有。
         */
        val allDebounceFunctions: CopyOnWriteArrayList<DebounceFunction<*>>
            get() = registry.snapshot()

        // 仅以弱引用持有全局键类型，避免插件自定义键类钉死 PluginClassLoader；共享服务端类随服务器存活不受单插件卸载影响
        private val globalTypeRegistry = ScopedWeakRegistry<Class<*>>("DebounceFunction.globalTypeCleanup") {}

        val globalTypes: CopyOnWriteArrayList<Class<*>>
            get() = globalTypeRegistry.snapshot()

        fun registerGlobalType(type: Class<*>) {
            globalTypeRegistry.registerUnique(type)
        }

        fun isGlobalType(type: Class<*>): Boolean {
            return globalTypeRegistry.containsIdentity(type)
        }

        fun addDebounceFunction(debounceFunction: DebounceFunction<*>) {
            debounceFunction.bindOwnerContext(debounceFunction.javaClass)
            registry.register(debounceFunction, debounceFunction.ownerContext ?: ScopedContext.currentOrNull())
        }

        private fun activeSetOf(ctx: PluginContext): MutableSet<DebounceFunction<*>> {
            val set = ctx.getOrPut(ACTIVE_KEY) { ConcurrentHashMap.newKeySet() }
            if (ctx.putIfAbsent(ACTIVE_CLEANUP_KEY, java.lang.Boolean.TRUE) == null) {
                ctx.registerCloseableOnce(ACTIVE_CLEANUP_KEY, AutoCloseable {
                    val snapshot = set.toList()
                    set.clear()
                    snapshot.forEach { it.clearAll() }
                })
            }
            return set
        }
    }
}

/**
 * 创建一个简单的防抖函数：
 * 不需要指定对象，直接执行操作。在指定时间内只执行一次函数，如果在这段时间内再次调用函数，则重新计时。
 *
 * 示例：
 * ```kotlin
 * // 创建一个 500 毫秒的防抖函数
 * val debouncedAction = debounce(500) {
 *     println("防抖后输出")
 * }
 *
 * // 连续调用
 * debouncedAction()
 * debouncedAction() // 重置计时
 * debouncedAction() // 重置计时
 *
 * // 等待 600 毫秒
 * Thread.sleep(600)
 *
 * // 最终只会输出一次：
 * // 防抖后输出
 * ```
 *
 * @param delay 防抖时间（单位：毫秒）
 * @param async 是否在异步线程执行，取决于当前线程
 * @param action 要执行的操作
 */
@Suppress("NOTHING_TO_INLINE")
inline fun debounce(
    delay: Long,
    async: Boolean = !isPrimaryThread,
    noinline action: () -> Unit = { },
): DebounceFunction.Singleton {
    return DebounceFunction.Singleton(delay, async, action)
}

/**
 * 创建基础防抖函数：
 * 针对特定对象（如玩家）使用。在指定时间内只执行一次函数，如果在这段时间内再次调用函数，则重新计时。
 *
 * 示例：
 * ```kotlin
 * // 创建一个 500 毫秒的防抖函数
 * val debouncedAction = debounce<Player>(500) { player ->
 *     println("玩家 ${player.name} 的防抖后输出")
 * }
 *
 * // 连续调用
 * debouncedAction(player)
 * debouncedAction(player) // 重置计时
 * debouncedAction(player) // 重置计时
 *
 * // 等待 600 毫秒
 * Thread.sleep(600)
 *
 * // 最终只会输出一次：
 * // 玩家 player 的防抖后输出
 * ```
 *
 * @param K 键类型（可以是 Player 或其他对象类型）
 * @param delay 防抖时间（单位：毫秒）
 * @param async 是否在异步线程执行，取决于当前线程
 * @param action 要执行的操作
 */
inline fun <reified K : Any> debounce(
    delay: Long,
    async: Boolean = !isPrimaryThread,
    noinline action: (K) -> Unit = { _ -> },
): DebounceFunction.Simple<K> {
    return DebounceFunction.Simple(K::class.java, delay, async, action)
}

/**
 * 创建带参数的防抖函数：
 * 针对特定对象（如玩家）使用。在指定时间内只执行一次函数，如果在这段时间内再次调用函数，则重新计时。
 * 与基础版本不同的是，这个版本可以传递额外的参数。
 *
 * 示例：
 * ```kotlin
 * // 创建一个 500 毫秒的防抖函数
 * val debouncedAction = debounce<Player, String>(500) { player, message ->
 *     println("玩家 ${player.name} 的防抖后输出：$message")
 * }
 *
 * // 连续调用
 * debouncedAction(player, "消息1")
 * debouncedAction(player, "消息2") // 重置计时
 * debouncedAction(player, "消息3") // 重置计时
 *
 * // 等待 600 毫秒
 * Thread.sleep(600)
 *
 * // 最终只会输出一次：
 * // 玩家 player 的防抖后输出：消息3
 * ```
 *
 * @param K 键类型（可以是 Player 或其他对象类型）
 * @param T 参数类型
 * @param delay 防抖时间（单位：毫秒）
 * @param async 是否在异步线程执行，取决于当前线程
 * @param action 要执行的操作
 */
inline fun <reified K : Any, T> debounce(
    delay: Long,
    async: Boolean = !isPrimaryThread,
    noinline action: (K, T) -> Unit = { _, _ -> },
): DebounceFunction.Parameterized<K, T> {
    return DebounceFunction.Parameterized(K::class.java, delay, async, action)
}

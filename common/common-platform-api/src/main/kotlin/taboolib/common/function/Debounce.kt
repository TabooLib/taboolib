package taboolib.common.function

import taboolib.common.TabooLib
import taboolib.common.platform.function.isPrimaryThread
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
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

    @Volatile
    private var ownerContext: PluginContext? = null

    init {
        bindOwnerContext(null)
    }

    protected fun bindOwnerContext(actionClass: Class<*>?) {
        if (ownerContext != null) {
            return
        }
        val resolved = ScopedContext.currentOrNull() ?: TabooLib.contextOfOrNull(actionClass) ?: return
        ownerContext = resolved
        // 绑定所属插件上下文生命周期，卸载/重载时统一摘除并取消挂起任务，防 ClassLoader 泄漏
        resolved.addCloseable(AutoCloseable {
            allDebounceFunctions.remove(this)
            clearAll()
        })
    }

    /**
     * 移除指定键的防抖任务
     * @param key 要移除的防抖任务的键
     */
    open fun removeKey(key: Any) {
        tokenMap.remove(key)
        futureMap.remove(key)?.cancel()
    }

    /**
     * 清除所有防抖任务
     * 取消所有正在执行的任务并清空任务映射表
     */
    open fun clearAll() {
        tokenMap.clear()
        futureMap.values.forEach { it.cancel() }
        futureMap.clear()
    }

    protected fun scheduleDebounced(key: K, delay: Long, block: () -> Unit) {
        val ctx = ownerContext ?: TabooLib.contextOfOrNull(block.javaClass)
        if (ctx != null && (ctx.isClosed || ctx.isStopped)) {
            return
        }
        val token = Any()
        tokenMap[key] = token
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
                if (tokenMap.remove(key, token)) {
                    futureMap.remove(key, this)
                }
            }
        }
        val future = if (ctx != null) {
            submit(async = async, delay = delay / 50, ctx = ctx, executor = runner)
        } else {
            submit(async = async, delay = delay / 50, executor = runner)
        }
        futureMap.put(key, future)?.cancel()
        if (tokenMap[key] !== token) {
            future.cancel()
            futureMap.remove(key, future)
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

        val allDebounceFunctions = CopyOnWriteArrayList<DebounceFunction<*>>()

        val globalTypes = CopyOnWriteArrayList<Class<*>>()

        fun registerGlobalType(type: Class<*>) {
            if (type !in globalTypes) {
                globalTypes += type
            }
        }

        fun isGlobalType(type: Class<*>): Boolean {
            return globalTypes.any { it == type }
        }

        fun addDebounceFunction(debounceFunction: DebounceFunction<*>) {
            allDebounceFunctions.add(debounceFunction)
            debounceFunction.bindOwnerContext(debounceFunction.javaClass)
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

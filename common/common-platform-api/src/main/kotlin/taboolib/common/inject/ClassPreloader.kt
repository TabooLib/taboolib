package taboolib.common.inject

import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 启动期低优先级后台并行类预加载器（严格 `initialize = false`，不执行 `<clinit>`、无业务副作用）。
 *
 * 利用多核空闲算力及服务端加载世界的墙钟空窗，提前完成 JAR 解压、平台字节码转译（如 Paper Commodore）
 * 与 JVM 类定义；所有任务均通过弱引用持有上下文与类加载器，插件关闭时立即中止，避免任何内存或类加载器泄漏。
 */
object ClassPreloader {

    val executor: ThreadPoolExecutor by lazy {
        val workers = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 6)
        ThreadPoolExecutor(
            workers,
            workers,
            5L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { runnable ->
            Thread(runnable, "TabooLib-Preload-${threadSeq.getAndIncrement()}").apply {
                isDaemon = true
                priority = (Thread.NORM_PRIORITY - 1).coerceAtLeast(Thread.MIN_PRIORITY)
            }
        }.apply {
            allowCoreThreadTimeOut(true)
        }
    }

    val threadSeq = AtomicInteger(1)
    val warmedKeys = ConcurrentHashMap.newKeySet<String>()
    val preloadedCore = ConcurrentHashMap.newKeySet<String>()

    /** 按唯一键提交一次后台低优先级预热任务（每 JVM 仅执行一次，适合各模块在唤醒期预热自身重型依赖类）。 */
    fun preloadOnce(key: String, vararg tasks: () -> Any?) {
        if (!warmedKeys.add(key)) {
            return
        }
        for (task in tasks) {
            executor.execute {
                runCatching { task() }
            }
        }
    }

    /**
     * 对一组索引命中的类名提交并行后台预加载；小规模集合（如单元测试）跳过以零开销返回。
     *
     * @param resolveMembers 需要顺带触发 `declaredMethods` / `declaredFields` 以预解析事件参数与子命令字段类型的类名集合
     */
    fun preload(
        ctx: PluginContext,
        view: ContextClassIndex,
        names: Collection<String>,
        resolveMethodsFor: Set<String> = emptySet(),
        resolveFieldsFor: Set<String> = emptySet(),
    ) {
        if (ctx.isClosed || names.size < 8) {
            return
        }
        val pluginLoader = ctx.pluginClassLoader
        val coreLoader = TabooLib::class.java.classLoader
        val pluginNames = ArrayList<String>()
        val coreNames = ArrayList<String>()
        for (name in names) {
            if (name in view.plugin) {
                pluginNames.add(name)
            } else if (preloadedCore.add(name)) {
                coreNames.add(name)
            }
        }
        if (pluginNames.isEmpty() && coreNames.isEmpty()) {
            return
        }
        val ctxRef = WeakReference(ctx)
        if (pluginLoader != null && pluginNames.isNotEmpty()) {
            submitBatch(ctxRef, WeakReference(pluginLoader), pluginNames, resolveMethodsFor, resolveFieldsFor)
        }
        if (coreLoader != null && coreNames.isNotEmpty()) {
            submitBatch(ctxRef, WeakReference(coreLoader), coreNames, resolveMethodsFor, resolveFieldsFor)
        }
    }

    fun submitBatch(
        ctxRef: WeakReference<PluginContext>,
        loaderRef: WeakReference<ClassLoader>,
        names: List<String>,
        resolveMethodsFor: Set<String>,
        resolveFieldsFor: Set<String>,
    ) {
        val workers = executor.corePoolSize.coerceAtLeast(1)
        val chunkSize = ((names.size + workers * 2 - 1) / (workers * 2)).coerceAtLeast(4)
        var i = 0
        while (i < names.size) {
            val end = (i + chunkSize).coerceAtMost(names.size)
            val slice = names.subList(i, end)
            executor.execute {
                for (name in slice) {
                    val ctx = ctxRef.get()
                    val cl = loaderRef.get()
                    if (ctx == null || ctx.isClosed || cl == null) {
                        return@execute
                    }
                    val cls = try {
                        Class.forName(name, false, cl)
                    } catch (_: Throwable) {
                        continue
                    }
                    if (name in resolveMethodsFor) {
                        runCatching { cls.declaredMethods }
                    }
                    if (name in resolveFieldsFor) {
                        runCatching { cls.declaredFields }
                    }
                }
            }
            i = end
        }
    }
}

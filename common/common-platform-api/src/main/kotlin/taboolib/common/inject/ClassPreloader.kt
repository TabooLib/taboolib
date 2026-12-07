package taboolib.common.inject

import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 启动期低优先级后台并行类预加载器（严格 `initialize = false`，不执行 `<clinit>`、无业务副作用）。
 *
 * 利用多核空闲算力及服务端加载世界的墙钟空窗，提前完成 JAR 解压、平台字节码转译（如 Paper Commodore）
 * 与 JVM 类定义；所有任务均通过弱引用持有上下文与类加载器，插件关闭时立即中止，避免任何内存或类加载器泄漏。
 */
internal object ClassPreloader {

    private val threadSeq = AtomicInteger(1)
    private val coreConfigWarmed = AtomicBoolean(false)
    private val preloadedCore = ConcurrentHashMap.newKeySet<String>()

    private val executor: ThreadPoolExecutor by lazy {
        val workers = 2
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

    private val CORE_CONFIG_SEEDS = arrayOf(
        "taboolib.module.configuration.YamlParser",
        "taboolib.library.configuration.BukkitYaml",
        "taboolib.library.configuration.YamlConstructor",
        "taboolib.library.configuration.YamlRepresenter",
        "org.yaml.snakeyaml_2_6.Yaml",
        "org.yaml.snakeyaml_2_6.DumperOptions",
        "org.yaml.snakeyaml_2_6.LoaderOptions",
        "org.yaml.snakeyaml_2_6.constructor.SafeConstructor",
        "org.yaml.snakeyaml_2_6.representer.Representer",
        "org.yaml.snakeyaml_2_6.parser.ParserImpl",
        "org.yaml.snakeyaml_2_6.scanner.ScannerImpl",
        "org.yaml.snakeyaml_2_6.composer.Composer",
        "org.yaml.snakeyaml_2_6.emitter.Emitter",
        "com.electronwill.nightconfig_3_6_7.core.CommentedConfig",
        "com.electronwill.nightconfig_3_6_7.core.file.CommentedFileConfig",
        "taboolib.module.lang.ResourceReader",
        "taboolib.deps.kotlin.sequences.SequencesKt",
        "taboolib.platform.type.BukkitPlayer",
    )

    /** 在 RuntimeEnv 挂载配置依赖后预热共享核配置/YAML 解析类（每 JVM 仅执行一次）。 */
    fun preloadCoreConfigIfPresent() {
        val coreLoader = TabooLib::class.java.classLoader ?: return
        if (coreLoader.getResource("org/yaml/snakeyaml_2_6/Yaml.class") == null) {
            return
        }
        if (!coreConfigWarmed.compareAndSet(false, true)) {
            return
        }
        val loaderRef = WeakReference(coreLoader)
        for (name in CORE_CONFIG_SEEDS) {
            if (!preloadedCore.add(name)) continue
            executor.execute {
                val cl = loaderRef.get() ?: return@execute
                runCatching { Class.forName(name, false, cl) }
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

    private fun submitBatch(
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

package taboolib.platform

import com.sun.management.ThreadMXBean as SunThreadMXBean
import org.bukkit.Bukkit
import org.bukkit.event.Event
import org.bukkit.event.HandlerList
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import taboolib.common.BinaryCache
import taboolib.common.LifeCycle
import taboolib.common.inject.ClassVisitorHandler
import taboolib.common.io.digest
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.runtime.kernel.KernelHooks
import java.io.File
import java.io.FileOutputStream
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.net.URL
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Deque
import java.util.LinkedHashMap
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Level
import java.util.logging.Logger
import java.util.zip.Deflater

/**
 * 60 插件规模多维度基准与压力测试独立执行器（由 scripts/e2e/benchmark_60_plugins.py 在干净独立 JVM 中分别以 cold / warm 模式调用）。
 */
object SixtyPluginBenchmarkRunner {

    class BenchEvent(var counter: Int = 0) : Event() {
        override fun getHandlers(): HandlerList = HANDLERS
        companion object {
            private val HANDLERS = HandlerList()
            @JvmStatic
            fun getHandlerList(): HandlerList = HANDLERS
        }
    }

    private class PluginChildFirstCL(urls: Array<URL>, parent: ClassLoader) : URLClassLoader(urls, parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            synchronized(getClassLoadingLock(name)) {
                findLoadedClass(name)?.let { return it }
                if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("taboolib.")
                    || name.startsWith("org.bukkit.") || name.startsWith("kotlin.")
                ) {
                    return super.loadClass(name, resolve)
                }
                return try {
                    findClass(name).also { if (resolve) resolveClass(it) }
                } catch (_: ClassNotFoundException) {
                    super.loadClass(name, resolve)
                }
            }
        }
    }

    /** 跨插件全局静态计数器（由生成的每个插件 @Awake 字节码直接累加，验证 60/60 生命周期真实触发） */
    object LifecycleHooks {
        @JvmField val constCount = AtomicInteger(0)
        @JvmField val enableCount = AtomicInteger(0)
        @JvmField val activeCount = AtomicInteger(0)
        @JvmField val disableCount = AtomicInteger(0)

        @JvmStatic fun onConst() { constCount.incrementAndGet() }
        @JvmStatic fun onEnable() { enableCount.incrementAndGet() }
        @JvmStatic fun onActive() { activeCount.incrementAndGet() }
        @JvmStatic fun onDisable() { disableCount.incrementAndGet() }

        fun reset() {
            constCount.set(0)
            enableCount.set(0)
            activeCount.set(0)
            disableCount.set(0)
        }
    }

    /** 用于 A/B 对照：模拟优化前的 ThreadLocal<ArrayDeque> + remove() + Runnable 实现 */
    private object LegacyScopedContext {
        private val STACK: ThreadLocal<Deque<PluginContext>> = ThreadLocal.withInitial { ArrayDeque() }
        fun runWith(ctx: PluginContext, task: Runnable) {
            val deque = STACK.get()
            deque.push(ctx)
            try {
                task.run()
            } finally {
                deque.pop()
                if (deque.isEmpty()) {
                    STACK.remove()
                }
            }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val opts = parseArgs(args)
        val mode = opts["mode"] ?: "cold"
        val workDir = File(opts["workdir"] ?: error("Missing --workdir"))
        val reportFile = File(opts["report"] ?: error("Missing --report"))
        val pluginCount = (opts["plugins"] ?: "60").toInt()
        val classesPerPlugin = (opts["classes"] ?: "120").toInt()
        val eventIterations = (opts["events"] ?: "1000000").toInt()
        val bigJarCount = (opts["bigjars"] ?: "60").toInt()
        val bigJarKb = (opts["bigjarkb"] ?: "2560").toInt()

        System.setProperty("bstats.relocatecheck", "false")
        // 初始化 Mock Bukkit 环境并安静掉测试日志噪音
        SharedBukkitPlatformTest.setupMockBukkitServer()
        Logger.getLogger("").level = Level.WARNING

        val pluginsDir = File(workDir, "plugins").apply { mkdirs() }
        val dataRoot = File(workDir, "data").apply { mkdirs() }
        val bigJarsDir = File(workDir, "bigjars").apply { mkdirs() }

        // 生成 60 个真实插件 JAR（冷启生成，温启直接复用同批 JAR）
        val jarGenStart = System.nanoTime()
        val pluginJars = ArrayList<File>(pluginCount)
        var totalPluginBytes = 0L
        for (i in 1..pluginCount) {
            val jar = File(pluginsDir, "BenchPlugin_%02d.jar".format(i))
            if (!jar.exists()) {
                generateRealisticPluginJar(jar, i, classesPerPlugin)
            }
            pluginJars += jar
            totalPluginBytes += jar.length()
        }
        val jarGenMs = (System.nanoTime() - jarGenStart) / 1_000_000.0

        val result = LinkedHashMap<String, Any>()
        result["mode"] = mode
        result["jvmVersion"] = System.getProperty("java.version") ?: "unknown"
        result["jvmVendor"] = System.getProperty("java.vendor") ?: "unknown"
        result["availableProcessors"] = Runtime.getRuntime().availableProcessors()
        result["maxHeapMb"] = round2(Runtime.getRuntime().maxMemory() / (1024.0 * 1024.0))
        result["pluginCount"] = pluginCount
        result["classesPerPlugin"] = classesPerPlugin
        result["totalBusinessClasses"] = pluginCount * classesPerPlugin
        result["totalPluginJarMb"] = round2(totalPluginBytes / (1024.0 * 1024.0))
        result["jarGenerationMs"] = round2(jarGenMs)

        // 基线内存/GC/线程快照
        forceFullGc()
        val baseMem = snapshotMemory()
        val baseGc = snapshotGc()
        val baseThreads = snapshotThreads()
        result["baselineMemory"] = baseMem
        result["baselineThreads"] = baseThreads

        // 若为 cold 模式，先清理这批插件可能残留的 BinaryCache
        LifecycleHooks.reset()

        val benchOutcome = runSixtyPluginsLifecycle(
            mode = mode,
            pluginJars = pluginJars,
            dataRoot = dataRoot,
            eventIterations = eventIterations,
            baseGc = baseGc
        )
        result.putAll(benchOutcome)

        // 卸载后强制 GC，验证 60/60 ClassLoader 100% 回收与内存回落
        val clRefs = benchOutcome["__clRefs"] as List<WeakReference<ClassLoader>>
        result.remove("__clRefs")
        val collectedCount = waitForClassLoaderGc(clRefs)
        val afterUnloadMem = snapshotMemory()
        val afterUnloadThreads = snapshotThreads()
        val afterUnloadGc = diffGc(baseGc, snapshotGc())

        result["unloadGc"] = linkedMapOf(
            "totalClassLoaders" to clRefs.size,
            "collectedClassLoaders" to collectedCount,
            "leakedClassLoaders" to (clRefs.size - collectedCount),
            "collectionRatePct" to round2(collectedCount * 100.0 / clRefs.size),
            "memoryAfterUnload" to afterUnloadMem,
            "threadsAfterUnload" to afterUnloadThreads,
            "cumulativeGc" to afterUnloadGc
        )

        // 仅在 cold 模式附加专项 A/B 对比基准：60 x 2.5MB (150MB) 大插件 JAR 指纹 I/O 对比
        if (mode == "cold") {
            result["fingerprintBenchmark"] = runFingerprintComparison(bigJarsDir, bigJarCount, bigJarKb)
        }

        reportFile.parentFile?.mkdirs()
        reportFile.writeText(toJson(result), StandardCharsets.UTF_8)
        println("[Benchmark:$mode] Finished. Report written to ${reportFile.absolutePath}")
    }

    /**
     * 在独立栈帧运行 60 插件完整生命周期 + 压测，返回强指标与 WeakReference 列表（避免主栈帧持强引用干扰 GC 验证）。
     */
    private fun runSixtyPluginsLifecycle(
        mode: String,
        pluginJars: List<File>,
        dataRoot: File,
        eventIterations: Int,
        baseGc: GcSnapshot,
    ): LinkedHashMap<String, Any> {
        val out = LinkedHashMap<String, Any>()
        val count = pluginJars.size
        val sessions = ArrayList<BukkitRuntime.BukkitSession>(count)
        val loaders = ArrayList<URLClassLoader>(count)
        val clRefs = ArrayList<WeakReference<ClassLoader>>(count)
        val mockPlugins = ArrayList<Plugin>(count)

        val gcBeforeStart = snapshotGc()

        // 1. 创建 60 个插件 ClassLoader + Session
        val tCreateStart = System.nanoTime()
        for (i in 0 until count) {
            val id = "BenchPlugin_%02d".format(i + 1)
            val jar = pluginJars[i]
            val cl = PluginChildFirstCL(arrayOf(jar.toURI().toURL()), this::class.java.classLoader)
            val dataDir = File(dataRoot, id).apply { mkdirs() }
            val plugin = createQuietMockPlugin(id, dataDir, cl)
            val session = BukkitRuntime.createAndAttach(plugin, id, "1.0.0", dataDir, jar, cl, "bench.p${i + 1}")
            if (mode == "cold") {
                val cacheId = BinaryCache.cacheIdFor(session.context)
                BinaryCache.drop("inject/platform-$cacheId")
                BinaryCache.drop("inject/candidates-v2-$cacheId")
                BinaryCache.drop("${jar.nameWithoutExtension}-${jar.absolutePath.digest().take(8)}")
            }
            loaders += cl
            clRefs += WeakReference(cl)
            mockPlugins += plugin
            sessions += session
        }
        val createMs = (System.nanoTime() - tCreateStart) / 1_000_000.0

        // 2. CONST 阶段（60 插件依次挂载、类扫描 / BinaryCache 恢复、PlatformFactory 注入）
        val tConstStart = System.nanoTime()
        val perPluginConstMs = DoubleArray(count)
        for (i in 0 until count) {
            val s = System.nanoTime()
            sessions[i].lifeCycle(LifeCycle.CONST)
            perPluginConstMs[i] = (System.nanoTime() - s) / 1_000_000.0
        }
        val constMs = (System.nanoTime() - tConstStart) / 1_000_000.0

        // 3. INIT 阶段
        val tInitStart = System.nanoTime()
        for (s in sessions) s.lifeCycle(LifeCycle.INIT)
        val initMs = (System.nanoTime() - tInitStart) / 1_000_000.0

        // 4. LOAD 阶段
        val tLoadStart = System.nanoTime()
        for (s in sessions) s.lifeCycle(LifeCycle.LOAD)
        val loadMs = (System.nanoTime() - tLoadStart) / 1_000_000.0

        // 5. ENABLE 阶段（不立刻 ACTIVE，先拍一张裁剪前的老年代 & ReflexClass 数量快照）
        val tEnableStart = System.nanoTime()
        for (s in sessions) s.lifeCycle(LifeCycle.ENABLE)
        val enableMs = (System.nanoTime() - tEnableStart) / 1_000_000.0

        val reflexBeforeTrim = sessions.sumOf { ClassVisitorHandler.getClasses(it.context).size }
        val gcBeforeProbe = snapshotGc()
        forceFullGc()
        val memBeforeTrim = snapshotMemory()
        val threadsAtPeak = snapshotThreads()
        val gcDuringProbe = diffGc(gcBeforeProbe, snapshotGc())

        // 6. ACTIVE 阶段（触发 ClassVisitorHandler ACTIVE 后 ReflexClass 裁剪）
        val tActiveStart = System.nanoTime()
        for (s in sessions) s.lifeCycle(LifeCycle.ACTIVE)
        val activeMs = (System.nanoTime() - tActiveStart) / 1_000_000.0

        val totalStartupMs = createMs + constMs + initMs + loadMs + enableMs + activeMs
        val rawGc = diffGc(gcBeforeStart, snapshotGc())
        val gcDuringStartup = linkedMapOf<String, Any>(
            "youngCount" to maxOf(0L, (rawGc["youngCount"] as Long) - (gcDuringProbe["youngCount"] as Long)),
            "youngTimeMs" to maxOf(0L, (rawGc["youngTimeMs"] as Long) - (gcDuringProbe["youngTimeMs"] as Long)),
            "oldCount" to maxOf(0L, (rawGc["oldCount"] as Long) - (gcDuringProbe["oldCount"] as Long)),
            "oldTimeMs" to maxOf(0L, (rawGc["oldTimeMs"] as Long) - (gcDuringProbe["oldTimeMs"] as Long))
        )

        val reflexAfterTrim = sessions.sumOf { ClassVisitorHandler.getClasses(it.context).size }
        forceFullGc()
        val memAfterTrim = snapshotMemory()

        // 7. 高频事件派发压测（1,000,000 次跨 60 插件事件派发 + A/B 对照）
        val eventBench = runEventDispatchBenchmark(sessions, eventIterations)

        // 8. 卸载全部 60 插件并校验 60/60 @Awake(DISABLE) 精准触发
        val tDisableStart = System.nanoTime()
        for (i in count - 1 downTo 0) {
            sessions[i].lifeCycle(LifeCycle.DISABLE)
            loaders[i].close()
        }
        val disableMs = (System.nanoTime() - tDisableStart) / 1_000_000.0

        out["startup"] = linkedMapOf(
            "createSessionsMs" to round2(createMs),
            "constMs" to round2(constMs),
            "constFirstPluginMs" to round2(perPluginConstMs[0]),
            "constPlugin2To60AvgMs" to round2(perPluginConstMs.drop(1).average()),
            "constP50Ms" to round2(percentile(perPluginConstMs, 0.50)),
            "constP95Ms" to round2(percentile(perPluginConstMs, 0.95)),
            "initMs" to round2(initMs),
            "loadMs" to round2(loadMs),
            "enableMs" to round2(enableMs),
            "activeMs" to round2(activeMs),
            "totalStartupMs" to round2(totalStartupMs),
            "avgPerPluginMs" to round2(totalStartupMs / count),
            "disableAllMs" to round2(disableMs),
            "gcDuringStartup" to gcDuringStartup
        )

        out["lifecycleVerification"] = linkedMapOf(
            "expected" to count,
            "constExecuted" to LifecycleHooks.constCount.get(),
            "enableExecuted" to LifecycleHooks.enableCount.get(),
            "activeExecuted" to LifecycleHooks.activeCount.get(),
            "disableExecuted" to LifecycleHooks.disableCount.get(),
            "allMatched" to (
                LifecycleHooks.constCount.get() == count &&
                    LifecycleHooks.enableCount.get() == count &&
                    LifecycleHooks.activeCount.get() == count &&
                    LifecycleHooks.disableCount.get() == count
            )
        )

        out["classVisitorMemoryTrim"] = linkedMapOf(
            "reflexClassesBeforeActive" to reflexBeforeTrim,
            "reflexClassesAfterActive" to reflexAfterTrim,
            "reductionPct" to round2((reflexBeforeTrim - reflexAfterTrim) * 100.0 / maxOf(1, reflexBeforeTrim)),
            "memoryBeforeTrim" to memBeforeTrim,
            "memoryAfterTrim" to memAfterTrim,
            "oldGenSavedMb" to round2((memBeforeTrim["oldGenUsedMb"] as Double) - (memAfterTrim["oldGenUsedMb"] as Double)),
            "heapSavedMb" to round2((memBeforeTrim["heapUsedMb"] as Double) - (memAfterTrim["heapUsedMb"] as Double))
        )

        out["threadsAtPeak"] = threadsAtPeak
        out["eventDispatchBenchmark"] = eventBench
        out["__clRefs"] = clRefs
        return out
    }

    /**
     * 高频事件派发微基准（精确测量线程级字节分配 bytes/op + 吞吐量，并同条件 A/B 对比优化前 ArrayDeque + lambda 模式）。
     */
    private fun runEventDispatchBenchmark(
        sessions: List<BukkitRuntime.BukkitSession>,
        iterations: Int,
    ): LinkedHashMap<String, Any> {
        val count = sessions.size
        val event = BenchEvent()
        val optimizedListeners = Array(count) { i ->
            BukkitListener.BukkitListener(BenchEvent::class.java, sessions[i].context) { e ->
                (e as BenchEvent).counter++
            }
        }
        val legacyConsumers = Array<(Any) -> Unit>(count) {
            { e -> (e as BenchEvent).counter++ }
        }
        val contexts = Array(count) { i -> sessions[i].context }

        // JIT 预热
        val warmup = 100_000
        for (i in 0 until warmup) {
            val idx = i % count
            optimizedListeners[idx].execute(optimizedListeners[idx], event)
        }
        for (i in 0 until warmup) {
            val idx = i % count
            LegacyScopedContext.runWith(contexts[idx], Runnable { legacyConsumers[idx](event) })
        }

        val sunThreadBean = ManagementFactory.getThreadMXBean() as? SunThreadMXBean
        val tid = Thread.currentThread().id

        // 1. 测量优化后（ScopedContext.push/pop + 无 lambda 分配）
        event.counter = 0
        val optAllocBefore = sunThreadBean?.getThreadAllocatedBytes(tid) ?: -1L
        val optGcBefore = snapshotGc()
        val optStart = System.nanoTime()
        for (i in 0 until iterations) {
            val idx = i % count
            optimizedListeners[idx].execute(optimizedListeners[idx], event)
        }
        val optNs = System.nanoTime() - optStart
        val optAllocAfter = sunThreadBean?.getThreadAllocatedBytes(tid) ?: -1L
        val optGcDiff = diffGc(optGcBefore, snapshotGc())
        val optAllocBytes = if (optAllocBefore >= 0 && optAllocAfter >= 0) maxOf(0L, optAllocAfter - optAllocBefore) else -1L
        check(event.counter == iterations) { "Optimized event count mismatch: ${event.counter} != $iterations" }

        // 2. 测量优化前对照（ThreadLocal<ArrayDeque> + remove + lambda）
        event.counter = 0
        val legAllocBefore = sunThreadBean?.getThreadAllocatedBytes(tid) ?: -1L
        val legGcBefore = snapshotGc()
        val legStart = System.nanoTime()
        for (i in 0 until iterations) {
            val idx = i % count
            LegacyScopedContext.runWith(contexts[idx], Runnable { legacyConsumers[idx](event) })
        }
        val legNs = System.nanoTime() - legStart
        val legAllocAfter = sunThreadBean?.getThreadAllocatedBytes(tid) ?: -1L
        val legGcDiff = diffGc(legGcBefore, snapshotGc())
        val legAllocBytes = if (legAllocBefore >= 0 && legAllocAfter >= 0) maxOf(0L, legAllocAfter - legAllocBefore) else -1L
        check(event.counter == iterations) { "Legacy event count mismatch: ${event.counter} != $iterations" }

        val optMs = optNs / 1_000_000.0
        val legMs = legNs / 1_000_000.0
        return linkedMapOf(
            "iterations" to iterations,
            "optimized" to linkedMapOf(
                "elapsedMs" to round2(optMs),
                "nsPerOp" to round2(optNs.toDouble() / iterations),
                "millionOpsPerSec" to round2(iterations / (optNs / 1000.0)),
                "totalAllocatedBytes" to optAllocBytes,
                "bytesPerOp" to round2(optAllocBytes.toDouble() / iterations),
                "gc" to optGcDiff
            ),
            "legacyBaseline" to linkedMapOf(
                "elapsedMs" to round2(legMs),
                "nsPerOp" to round2(legNs.toDouble() / iterations),
                "millionOpsPerSec" to round2(iterations / (legNs / 1000.0)),
                "totalAllocatedBytes" to legAllocBytes,
                "bytesPerOp" to round2(legAllocBytes.toDouble() / iterations),
                "gc" to legGcDiff
            ),
            "speedupX" to round2(legNs.toDouble() / maxOf(1L, optNs))
        )
    }

    /**
     * 60 x 2.5MB (~150MB) 模拟大型生产插件 JAR 指纹对比：fastFileFingerprint vs 全文件 SHA-1。
     */
    private fun runFingerprintComparison(dir: File, count: Int, sizeKb: Int): LinkedHashMap<String, Any> {
        val jars = ArrayList<File>(count)
        val payload = ByteArray(sizeKb * 1024)
        Random(20261130L).nextBytes(payload)
        var totalBytes = 0L
        for (i in 1..count) {
            val f = File(dir, "LargePlugin_%02d.jar".format(i))
            if (!f.exists()) {
                payload[0] = (i and 0xFF).toByte()
                JarOutputStream(FileOutputStream(f)).use { jos ->
                    jos.setLevel(Deflater.NO_COMPRESSION)
                    jos.putNextEntry(JarEntry("assets/data_$i.bin"))
                    jos.write(payload)
                    jos.closeEntry()
                }
            }
            jars += f
            totalBytes += f.length()
        }

        val sunThreadBean = ManagementFactory.getThreadMXBean() as? SunThreadMXBean
        val tid = Thread.currentThread().id

        // 1. 全文件 SHA-1（优化前行为）
        val fullAllocBefore = sunThreadBean?.getThreadAllocatedBytes(tid) ?: -1L
        val fullStart = System.nanoTime()
        var fullHashSink = 0
        for (f in jars) {
            fullHashSink = fullHashSink xor f.digest().hashCode()
        }
        val fullMs = (System.nanoTime() - fullStart) / 1_000_000.0
        val fullAllocAfter = sunThreadBean?.getThreadAllocatedBytes(tid) ?: -1L

        // 2. fastFileFingerprint（优化后行为）
        val fastAllocBefore = sunThreadBean?.getThreadAllocatedBytes(tid) ?: -1L
        val fastStart = System.nanoTime()
        var fastHashSink = 0
        for (f in jars) {
            fastHashSink = fastHashSink xor BinaryCache.fastFileFingerprint(f).hashCode()
        }
        val fastMs = (System.nanoTime() - fastStart) / 1_000_000.0
        val fastAllocAfter = sunThreadBean?.getThreadAllocatedBytes(tid) ?: -1L

        return linkedMapOf(
            "jarCount" to count,
            "totalSizeMb" to round2(totalBytes / (1024.0 * 1024.0)),
            "fullSha1Ms" to round2(fullMs),
            "fullSha1AllocMb" to round2(maxOf(0L, fullAllocAfter - fullAllocBefore) / (1024.0 * 1024.0)),
            "fastFingerprintMs" to round2(fastMs),
            "fastFingerprintAllocMb" to round2(maxOf(0L, fastAllocAfter - fastAllocBefore) / (1024.0 * 1024.0)),
            "speedupX" to round2(fullMs / maxOf(0.01, fastMs)),
            "sinkChecksum" to (fullHashSink xor fastHashSink)
        )
    }

    /**
     * 生成贴近真实业务插件的 JAR：
     * - 1 个带 @Awake(CONST/ENABLE/ACTIVE/DISABLE) 的主生命周期类；
     * - (classesPerPlugin - 1) 个含字段与方法的业务模型类；
     * - 1 份 256 KB 模拟配置/语言/资源文件。
     */
    private fun generateRealisticPluginJar(jarFile: File, index: Int, classesPerPlugin: Int) {
        val pkg = "bench/p$index"
        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            // 主生命周期类
            val hookInternal = "$pkg/PluginLifecycleHook"
            jos.putNextEntry(JarEntry("$hookInternal.class"))
            jos.write(generateLifecycleHookClass(hookInternal))
            jos.closeEntry()

            // 业务模型类（模拟真实插件中大量带字段、方法与常规注解的数据/服务类）
            for (c in 1 until classesPerPlugin) {
                val modelInternal = "$pkg/model/ServiceModel_$c"
                jos.putNextEntry(JarEntry("$modelInternal.class"))
                jos.write(generateBusinessModelClass(modelInternal, index, c))
                jos.closeEntry()
            }

            // 256 KB 模拟插件内资源
            val res = ByteArray(256 * 1024) { ((it + index) and 0x7F).toByte() }
            jos.putNextEntry(JarEntry("lang/zh_CN.yml"))
            jos.write(res)
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(jarFile, "META-INF/taboolib/index")
    }

    private fun generateLifecycleHookClass(internalName: String): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        // 默认构造
        val init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
        init.visitCode()
        init.visitVarInsn(Opcodes.ALOAD, 0)
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        init.visitInsn(Opcodes.RETURN)
        init.visitMaxs(1, 1)
        init.visitEnd()

        val ownerHooks = LifecycleHooks::class.java.name.replace('.', '/')
        val stages = listOf(
            Triple("onConstHook", "CONST", "onConst"),
            Triple("onEnableHook", "ENABLE", "onEnable"),
            Triple("onActiveHook", "ACTIVE", "onActive"),
            Triple("onDisableHook", "DISABLE", "onDisable")
        )
        for ((methodName, lifeCycleEnum, targetMethod) in stages) {
            val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, methodName, "()V", null, null)
            val av = mv.visitAnnotation("Ltaboolib/common/platform/Awake;", true)
            av.visitEnum("value", "Ltaboolib/common/LifeCycle;", lifeCycleEnum)
            av.visitEnd()
            mv.visitCode()
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, ownerHooks, targetMethod, "()V", false)
            mv.visitInsn(Opcodes.RETURN)
            mv.visitMaxs(0, 0)
            mv.visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun generateBusinessModelClass(internalName: String, pluginIdx: Int, modelIdx: Int): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        // 6 个字段 + 4 个方法，接近真实业务 DTO/Manager 类的 ASM 结构密度
        cw.visitField(Opcodes.ACC_PRIVATE, "id", "I", null, null).visitEnd()
        cw.visitField(Opcodes.ACC_PRIVATE, "name", "Ljava/lang/String;", null, null).visitEnd()
        cw.visitField(Opcodes.ACC_PRIVATE, "score", "D", null, null).visitEnd()
        cw.visitField(Opcodes.ACC_PRIVATE, "active", "Z", null, null).visitEnd()
        cw.visitField(Opcodes.ACC_PRIVATE, "timestamp", "J", null, null).visitEnd()
        cw.visitField(Opcodes.ACC_PRIVATE, "tags", "Ljava/util/List;", "Ljava/util/List<Ljava/lang/String;>;", null).visitEnd()

        val init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
        init.visitCode()
        init.visitVarInsn(Opcodes.ALOAD, 0)
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        init.visitInsn(Opcodes.RETURN)
        init.visitMaxs(1, 1)
        init.visitEnd()

        for (m in 1..4) {
            val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "compute$m", "(I)I", null, null)
            mv.visitCode()
            mv.visitVarInsn(Opcodes.ILOAD, 1)
            mv.visitLdcInsn(pluginIdx * 31 + modelIdx + m)
            mv.visitInsn(Opcodes.IADD)
            mv.visitInsn(Opcodes.IRETURN)
            mv.visitMaxs(2, 2)
            mv.visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun createQuietMockPlugin(name: String, dataFolder: File, cl: ClassLoader): Plugin {
        val desc = PluginDescriptionFile(name, "1.0.0", "bench.Main")
        val logger = Logger.getLogger("bench.$name").apply {
            useParentHandlers = false
            level = Level.OFF
        }
        return Proxy.newProxyInstance(cl, arrayOf(Plugin::class.java)) { _, method, _ ->
            when (method.name) {
                "getName" -> name
                "getDescription" -> desc
                "getDataFolder" -> dataFolder
                "getLogger" -> logger
                "isEnabled" -> true
                "getServer" -> Bukkit.getServer()
                "toString" -> "BenchPlugin($name)"
                "hashCode" -> System.identityHashCode(desc)
                "equals" -> false
                else -> null
            }
        } as Plugin
    }

    private fun waitForClassLoaderGc(refs: List<WeakReference<ClassLoader>>): Int {
        for (attempt in 1..12) {
            System.gc()
            System.runFinalization()
            Thread.sleep(60)
            if (refs.all { it.get() == null }) {
                break
            }
        }
        return refs.count { it.get() == null }
    }

    private fun forceFullGc() {
        for (i in 0 until 3) {
            System.gc()
            System.runFinalization()
            Thread.sleep(40)
        }
    }

    private data class GcSnapshot(val youngCount: Long, val youngTimeMs: Long, val oldCount: Long, val oldTimeMs: Long)

    private fun snapshotGc(): GcSnapshot {
        var yc = 0L; var yt = 0L; var oc = 0L; var ot = 0L
        for (gc in ManagementFactory.getGarbageCollectorMXBeans()) {
            val c = maxOf(0L, gc.collectionCount)
            val t = maxOf(0L, gc.collectionTime)
            val n = gc.name.lowercase()
            if (n.contains("old") || n.contains("mark") || n.contains("full") || n.contains("major") || n.contains("mixed")) {
                oc += c; ot += t
            } else {
                yc += c; yt += t
            }
        }
        return GcSnapshot(yc, yt, oc, ot)
    }

    private fun diffGc(before: GcSnapshot, after: GcSnapshot): LinkedHashMap<String, Any> = linkedMapOf(
        "youngCount" to (after.youngCount - before.youngCount),
        "youngTimeMs" to (after.youngTimeMs - before.youngTimeMs),
        "oldCount" to (after.oldCount - before.oldCount),
        "oldTimeMs" to (after.oldTimeMs - before.oldTimeMs)
    )

    private fun snapshotMemory(): LinkedHashMap<String, Any> {
        val mem = ManagementFactory.getMemoryMXBean()
        val heapUsed = mem.heapMemoryUsage.used
        val heapCommitted = mem.heapMemoryUsage.committed
        var oldGenUsed = 0L
        var metaspaceUsed = 0L
        var codeCacheUsed = 0L
        for (pool in ManagementFactory.getMemoryPoolMXBeans()) {
            val n = pool.name.lowercase()
            val used = pool.usage?.used ?: 0L
            if (pool.type == MemoryType.HEAP && (n.contains("old") || n.contains("tenured"))) {
                oldGenUsed += used
            } else if (pool.type == MemoryType.NON_HEAP && n.contains("metaspace")) {
                metaspaceUsed += used
            } else if (pool.type == MemoryType.NON_HEAP && n.contains("code")) {
                codeCacheUsed += used
            }
        }
        var directUsed = 0L
        var directCount = 0L
        for (bp in ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java)) {
            if (bp.name == "direct") {
                directUsed = bp.memoryUsed
                directCount = bp.count
            }
        }
        val mb = 1024.0 * 1024.0
        return linkedMapOf(
            "heapUsedMb" to round2(heapUsed / mb),
            "heapCommittedMb" to round2(heapCommitted / mb),
            "oldGenUsedMb" to round2(oldGenUsed / mb),
            "metaspaceUsedMb" to round2(metaspaceUsed / mb),
            "codeCacheUsedMb" to round2(codeCacheUsed / mb),
            "directMemoryMb" to round2(directUsed / mb),
            "directBufferCount" to directCount,
            "loadedClassCount" to ManagementFactory.getClassLoadingMXBean().loadedClassCount
        )
    }

    private fun snapshotThreads(): LinkedHashMap<String, Any> {
        val all = Thread.getAllStackTraces().keys
        val bstats = all.filter { it.name.contains("bStats", ignoreCase = true) }
        val nonDaemonBstats = bstats.count { !it.isDaemon }
        return linkedMapOf(
            "totalThreads" to all.size,
            "bStatsThreads" to bstats.size,
            "bStatsNonDaemonThreads" to nonDaemonBstats,
            "bStatsThreadNames" to bstats.map { "${it.name}(daemon=${it.isDaemon})" }
        )
    }

    private fun percentile(values: DoubleArray, p: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.copyOf().apply { sort() }
        val idx = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
        return sorted[idx]
    }

    private fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0

    private fun parseArgs(args: Array<String>): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a.startsWith("--") && i + 1 < args.size) {
                map[a.substring(2)] = args[i + 1]
                i += 2
            } else {
                i++
            }
        }
        return map
    }

    private fun toJson(value: Any?): String = when (value) {
        null -> "null"
        is Boolean, is Number -> value.toString()
        is String -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (k, v) -> "${toJson(k.toString())}:${toJson(v)}" }
        is Iterable<*> -> value.joinToString(",", "[", "]") { toJson(it) }
        else -> toJson(value.toString())
    }
}

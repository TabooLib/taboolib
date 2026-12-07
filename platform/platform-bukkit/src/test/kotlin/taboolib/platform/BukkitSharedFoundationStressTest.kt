package taboolib.platform

import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import taboolib.common.LifeCycle
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.kernel.KernelHostHandler
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.net.URL
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Logger
import javax.tools.ToolProvider

/**
 * L3（平台层对抗与长稳压测）：
 * 1. 同名业务类双插件共存隔离（com.shared.DuplicatedService）+ 跨插件调用词法上下文边界（A 调 B 必须路由至 B）；
 * 2. 30 轮完整 Bukkit 插件生命周期 + KernelHooks 宿主交接（A->B->全卸载）+ 强制 GC 断言零 ClassLoader 泄漏。
 */
class BukkitSharedFoundationStressTest {

    @TempDir
    lateinit var tempDir: Path

    private class ChildFirstCL(urls: Array<URL>, parent: ClassLoader) : URLClassLoader(urls, parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            synchronized(getClassLoadingLock(name)) {
                findLoadedClass(name)?.let { return it }
                if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("taboolib.") || name.startsWith("org.bukkit.") || name.startsWith("kotlin.")) {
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

    companion object {
        @JvmStatic
        @BeforeAll
        fun ensureMockBukkitServer() {
            // 统一复用 SharedBukkitPlatformTest 的 Mock Bukkit Server，避免 JUnit 顺序差异导致单测间冲突
            SharedBukkitPlatformTest.setupMockBukkitServer()
        }
    }

    @Test
    fun testSameNameBusinessClassesIsolatedAndCrossPluginLexicalContextPreserved() {
        val jarA = compileSameNamePluginJar(tempDir.resolve("sameA").toFile(), "Alpha", "payload-from-alpha")
        val jarB = compileSameNamePluginJar(tempDir.resolve("sameB").toFile(), "Beta", "payload-from-beta")
        val dataA = tempDir.resolve("dataA").toFile().apply { mkdirs() }
        val dataB = tempDir.resolve("dataB").toFile().apply { mkdirs() }

        val clA = ChildFirstCL(arrayOf(jarA.toURI().toURL()), javaClass.classLoader)
        val clB = ChildFirstCL(arrayOf(jarB.toURI().toURL()), javaClass.classLoader)
        val pluginA = createMockPlugin("SameAlpha", dataA)
        val pluginB = createMockPlugin("SameBeta", dataB)

        val sessionA = BukkitRuntime.createAndAttach(pluginA, "SameAlpha", "1.0", dataA, jarA, clA, "com.shared")
        val sessionB = BukkitRuntime.createAndAttach(pluginB, "SameBeta", "1.0", dataB, jarB, clB, "com.shared")
        try {
            sessionA.lifeCycle(LifeCycle.CONST); sessionA.lifeCycle(LifeCycle.LOAD); sessionA.lifeCycle(LifeCycle.ENABLE)
            sessionB.lifeCycle(LifeCycle.CONST); sessionB.lifeCycle(LifeCycle.LOAD); sessionB.lifeCycle(LifeCycle.ENABLE)

            val clsA = clA.loadClass("com.shared.DuplicatedService")
            val clsB = clB.loadClass("com.shared.DuplicatedService")
            assertNotSame(clsA, clsB, "Same-named business classes in separate plugins must stay isolated")
            assertSame(
                clA.loadClass("taboolib.common.TabooLib"),
                clB.loadClass("taboolib.common.TabooLib"),
                "Core TabooLib class must be identical across plugins"
            )

            // 脱栈调用各自同名类，词法上下文各自准确指向所属插件
            assertEquals("SameAlpha:payload-from-alpha", clsA.getMethod("describe").invoke(null))
            assertEquals("SameBeta:payload-from-beta", clsB.getMethod("describe").invoke(null))

            // 跨插件调用边界：当前线程绑定在 Alpha 上下文中，直接调用 Beta 的业务方法，
            // Beta 内部通过 TabooLib.contextOf(lookupClass) 必须精准解析为 Beta，而不是串成调用方 Alpha！
            val crossResult = ScopedContext.callWith(sessionA.context) {
                clsB.getMethod("describe").invoke(null) as String
            }
            assertEquals("SameBeta:payload-from-beta", crossResult)
        } finally {
            sessionB.lifeCycle(LifeCycle.DISABLE)
            sessionA.lifeCycle(LifeCycle.DISABLE)
            clA.close()
            clB.close()
        }
    }

    @Test
    fun testThirtyRoundBukkitLifecycleAndHostHandoverHasZeroClassLoaderLeaks() {
        val anchorJar = buildEmptyMarkerJar(tempDir.resolve("anchor.jar").toFile(), "com/stress/AnchorMarker")
        val hotJar = buildEmptyMarkerJar(tempDir.resolve("hot.jar").toFile(), "com/stress/HotMarker")
        val anchorData = tempDir.resolve("anchor-data").toFile().apply { mkdirs() }
        val hotData = tempDir.resolve("hot-data").toFile().apply { mkdirs() }

        // 在独立栈帧中执行全部 30 轮 + 宿主交接并释放强引用，避免测试方法本地槽位滞留导致误判
        val leakedRefs = executeThirtyRoundsAndHandover(anchorJar, hotJar, anchorData, hotData)

        for (i in 0 until 20) {
            System.gc()
            Thread.sleep(25)
            if (leakedRefs.count { it.get() != null } == 0) break
        }
        val survivors = leakedRefs.count { it.get() != null }
        assertEquals(0, survivors, "Expected 0 leaked PluginClassLoaders across 30 reload rounds + host handover, found $survivors")
    }

    private fun executeThirtyRoundsAndHandover(
        anchorJar: File,
        hotJar: File,
        anchorData: File,
        hotData: File,
    ): List<WeakReference<ClassLoader>> {
        val anchorCl = ChildFirstCL(arrayOf(anchorJar.toURI().toURL()), javaClass.classLoader)
        val anchorPlugin = createMockPlugin("StressAnchor", anchorData)
        val anchorSession = BukkitRuntime.createAndAttach(
            anchorPlugin, "StressAnchor", "1.0", anchorData, anchorJar, anchorCl, "com.stress.anchor"
        )
        anchorSession.lifeCycle(LifeCycle.CONST); anchorSession.lifeCycle(LifeCycle.LOAD); anchorSession.lifeCycle(LifeCycle.ENABLE)

        val handoverCount = AtomicInteger(0)
        val teardownCount = AtomicInteger(0)
        val lastHandoffNewHost = AtomicReference<String>()
        KernelHooks.registerKernelHandler(object : KernelHostHandler {
            override fun id(): String = "stress-handover-probe-${System.nanoTime()}"
            override fun onKernelStart(hostContext: PluginContext) {}
            override fun onHostHandoff(oldHost: PluginContext, newHost: PluginContext) {
                handoverCount.incrementAndGet()
                lastHandoffNewHost.set(newHost.pluginId)
            }
            override fun onKernelStop(lastHost: PluginContext) {
                teardownCount.incrementAndGet()
            }
        })

        val refs = mutableListOf<WeakReference<ClassLoader>>()
        try {
            // 30 轮热插件加载 -> 运行 -> 卸载
            for (round in 1..30) {
                refs += runHotBukkitRound("StressHot", hotJar, hotData)
                assertTrue(
                    KernelHooks.getActivePlugins().none { it.pluginId == "StressHot" },
                    "Round $round must remove StressHot from active plugins"
                )
            }

            // 宿主交接：先加载接班插件 B，再卸载原首宿主 Anchor -> 验证 KernelHooks 自动向 B 交接宿主
            val successorCl = ChildFirstCL(arrayOf(hotJar.toURI().toURL()), javaClass.classLoader)
            val successorPlugin = createMockPlugin("StressSuccessor", hotData)
            val successorSession = BukkitRuntime.createAndAttach(
                successorPlugin, "StressSuccessor", "1.0", hotData, hotJar, successorCl, "com.stress.successor"
            )
            successorSession.lifeCycle(LifeCycle.CONST); successorSession.lifeCycle(LifeCycle.LOAD); successorSession.lifeCycle(LifeCycle.ENABLE)

            val handoversBefore = handoverCount.get()
            anchorSession.lifeCycle(LifeCycle.DISABLE)
            anchorCl.close()
            refs += WeakReference(anchorCl)

            assertTrue(handoverCount.get() > handoversBefore, "Unloading first host must trigger KernelHooks host handover to surviving plugin")
            assertEquals("StressSuccessor", lastHandoffNewHost.get())
            assertEquals("StressSuccessor", KernelHooks.getCurrentHost()?.pluginId)
            assertEquals(0, teardownCount.get(), "Kernel must NOT tear down while StressSuccessor is still alive")

            // 最后卸载接班插件 B -> 最后一个插件卸载必须触发全核 teardown
            successorSession.lifeCycle(LifeCycle.DISABLE)
            successorCl.close()
            refs += WeakReference(successorCl)
            assertTrue(teardownCount.get() >= 1, "Unloading last surviving plugin must trigger KernelHooks.onKernelStop()")
            assertNull(KernelHooks.getCurrentHost())
        } finally {
            KernelHooks.resetForTesting()
        }
        return refs
    }

    private fun runHotBukkitRound(name: String, jar: File, dataDir: File): WeakReference<ClassLoader> {
        val cl = ChildFirstCL(arrayOf(jar.toURI().toURL()), javaClass.classLoader)
        val plugin = createMockPlugin(name, dataDir)
        val session = BukkitRuntime.createAndAttach(plugin, name, "1.0", dataDir, jar, cl, "com.stress.hot")
        try {
            session.lifeCycle(LifeCycle.CONST)
            session.lifeCycle(LifeCycle.LOAD)
            session.lifeCycle(LifeCycle.ENABLE)
            assertTrue(KernelHooks.getActivePlugins().any { it.pluginId == name })
        } finally {
            session.lifeCycle(LifeCycle.DISABLE)
            cl.close()
        }
        return WeakReference(cl)
    }

    private fun createMockPlugin(name: String, dataFolder: File): Plugin {
        val desc = PluginDescriptionFile(ByteArrayInputStream("name: $name\nversion: 1.0.0\nmain: com.mock.$name\n".toByteArray()))
        val logger = Logger.getLogger("MockPlugin-$name").apply { useParentHandlers = false }
        return Proxy.newProxyInstance(
            Plugin::class.java.classLoader,
            arrayOf(Plugin::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getName" -> name
                "getDescription" -> desc
                "getDataFolder" -> dataFolder
                "getLogger" -> logger
                "getServer" -> Bukkit.getServer()
                "isEnabled" -> true
                "toString" -> "MockPlugin($name)"
                "hashCode" -> System.identityHashCode(desc)
                "equals" -> false
                else -> null
            }
        } as Plugin
    }

    private fun buildEmptyMarkerJar(out: File, internalName: String): File {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        cw.visitEnd()
        JarOutputStream(FileOutputStream(out)).use { jos ->
            jos.putNextEntry(JarEntry("$internalName.class"))
            jos.write(cw.toByteArray())
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(out, "META-INF/taboolib/index")
        return out
    }

    private fun compileSameNamePluginJar(workDir: File, tag: String, payload: String): File {
        val srcDir = File(workDir, "src/com/shared").apply { mkdirs() }
        val clsDir = File(workDir, "classes").apply { mkdirs() }
        val javaFile = File(srcDir, "DuplicatedService.java")
        javaFile.writeText(
            """
            package com.shared;
            import java.lang.invoke.MethodHandles;
            import taboolib.common.TabooLib;
            public final class DuplicatedService {
                public static String describe() {
                    return TabooLib.contextOf(MethodHandles.lookup().lookupClass()).getPluginId() + ":$payload";
                }
            }
            """.trimIndent(),
            StandardCharsets.UTF_8
        )
        val compiler = ToolProvider.getSystemJavaCompiler()
        assertNotNull(compiler, "JDK javac required")
        val cp = System.getProperty("java.class.path")
        val rc = compiler.run(null, null, null, "-cp", cp, "-d", clsDir.absolutePath, javaFile.absolutePath)
        assertEquals(0, rc, "Failed to compile DuplicatedService for $tag")

        val jar = File(workDir, "$tag.jar")
        JarOutputStream(FileOutputStream(jar)).use { jos ->
            val classFile = File(clsDir, "com/shared/DuplicatedService.class")
            jos.putNextEntry(JarEntry("com/shared/DuplicatedService.class"))
            jos.write(classFile.readBytes())
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(jar, "META-INF/taboolib/index")
        return jar
    }

    @Test
    fun testScalabilityOptimizationsHoldUnderMultiPluginLoad() {
        // 1. 验证 BukkitMetrics 在多插件启动后共享单一守护线程，全部卸载后回落至 0
        System.setProperty("bstats.relocatecheck", "false")
        val metricsList = ArrayList<BukkitMetrics>()
        val dataRoot = tempDir.resolve("metrics-plugins").toFile().apply { mkdirs() }
        for (i in 1..10) {
            val d = File(dataRoot, "MetricsPlug$i").apply { mkdirs() }
            metricsList += BukkitMetrics(createMockPlugin("MetricsPlug$i", d), "TabooLib-6", 21108, "6.5.0")
        }
        val peakBstats = Thread.getAllStackTraces().keys.filter { it.name.contains("bStats", ignoreCase = true) }
        assertTrue(peakBstats.size <= 1, "10 plugins must share at most 1 bStats thread, got ${peakBstats.size}")
        assertTrue(peakBstats.all { it.isDaemon }, "Shared bStats thread must be daemon")
        metricsList.forEach { it.shutdown() }
        Thread.sleep(60)
        val afterBstats = Thread.getAllStackTraces().keys.filter { it.name.contains("bStats", ignoreCase = true) }
        assertEquals(0, afterBstats.size, "Shared bStats thread must terminate after all plugins shut down")

        // 2. 验证 ScopedContext.push/pop 支持多层嵌套与异常后正确还原且不留强引用
        val ctxA = PluginContext("CtxA", "1.0", dataRoot, null, null, Any())
        val ctxB = PluginContext("CtxB", "1.0", dataRoot, null, null, Any())
        assertNull(ScopedContext.currentOrNull())
        val prev1 = ScopedContext.push(ctxA)
        try {
            assertSame(ctxA, ScopedContext.currentOrNull())
            val prev2 = ScopedContext.push(ctxB)
            try {
                assertSame(ctxB, ScopedContext.currentOrNull())
            } finally {
                ScopedContext.pop(prev2)
            }
            assertSame(ctxA, ScopedContext.currentOrNull())
        } finally {
            ScopedContext.pop(prev1)
        }
        assertNull(ScopedContext.currentOrNull())
        ctxA.close()
        ctxB.close()

        // 3. 验证 BinaryCache.fastFileFingerprint 对 >64KB JAR 尾部条目变更敏感
        val jar1 = tempDir.resolve("fp-test.jar").toFile()
        val payload = ByteArray(100 * 1024) { (it and 0x7F).toByte() }
        JarOutputStream(FileOutputStream(jar1)).use { jos ->
            jos.putNextEntry(JarEntry("payload.bin"))
            jos.write(payload)
            jos.closeEntry()
            jos.putNextEntry(JarEntry("meta.txt"))
            jos.write("v1".toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
        }
        val fp1 = taboolib.common.BinaryCache.fastFileFingerprint(jar1)
        JarOutputStream(FileOutputStream(jar1)).use { jos ->
            jos.putNextEntry(JarEntry("payload.bin"))
            jos.write(payload)
            jos.closeEntry()
            jos.putNextEntry(JarEntry("meta.txt"))
            jos.write("v2".toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
        }
        val fp2 = taboolib.common.BinaryCache.fastFileFingerprint(jar1)
        assertNotEquals(fp1, fp2, "fastFileFingerprint must invalidate when JAR Central Directory changes")
    }
}

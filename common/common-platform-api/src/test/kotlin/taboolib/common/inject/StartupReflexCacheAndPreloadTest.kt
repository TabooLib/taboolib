package taboolib.common.inject

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.tabooproject.reflex.ReflexClass
import org.tabooproject.reflex.ReflexClassMap
import org.tabooproject.reflex.index.ClassIndexWriter
import taboolib.common.BinaryCache
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.io.PluginClassIndex
import taboolib.common.io.TABOOLIB_INDEX_ENTRY
import taboolib.common.platform.Awake
import taboolib.common.platform.PluginBootstrap
import taboolib.common.runtime.PluginContext
import java.io.File
import java.lang.ref.WeakReference
import java.net.URL
import java.net.URLClassLoader
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

class StartupReflexCacheAndPreloadTest {

    @Retention(AnnotationRetention.RUNTIME)
    annotation class PreloadClassTag

    @Retention(AnnotationRetention.RUNTIME)
    annotation class PreloadMethodTag

    @Retention(AnnotationRetention.RUNTIME)
    annotation class PreloadFieldTag

    class PreloadTargetParam
    class PreloadTargetField

    @PreloadClassTag
    class PreloadSampleA

    @PreloadClassTag
    class PreloadSampleB(@field:PreloadFieldTag @JvmField var f: String = "")

    @PreloadClassTag
    class PreloadSampleC {
        @PreloadMethodTag
        fun m() {}
    }

    @Suppress("UNUSED_PARAMETER")
    object PreloadTarget1 { init { error("clinit") }; @PreloadMethodTag fun h(p: PreloadTargetParam) {} }
    @Suppress("UNUSED_PARAMETER")
    object PreloadTarget2 { init { error("clinit") }; @PreloadMethodTag fun h(p: PreloadTargetParam) {} }
    @Suppress("UNUSED_PARAMETER")
    object PreloadTarget3 { init { error("clinit") }; @PreloadMethodTag fun h(p: PreloadTargetParam) {} }
    @Suppress("UNUSED_PARAMETER")
    object PreloadTarget4 { init { error("clinit") }; @PreloadMethodTag fun h(p: PreloadTargetParam) {} }
    object PreloadTarget5 { init { error("clinit") }; @field:PreloadFieldTag @JvmField var f: PreloadTargetField? = null }
    object PreloadTarget6 { init { error("clinit") }; @field:PreloadFieldTag @JvmField var f: PreloadTargetField? = null }
    object PreloadTarget7 { init { error("clinit") }; @field:PreloadFieldTag @JvmField var f: PreloadTargetField? = null }
    object PreloadTarget8 { init { error("clinit") }; @field:PreloadFieldTag @JvmField var f: PreloadTargetField? = null }
    @PreloadClassTag
    class PreloadTargetUnused

    @Awake
    class PreloadMethodVisitor : ClassVisitor(0) {
        override fun getLifeCycle(): LifeCycle = LifeCycle.ENABLE
        override fun targetMethodAnnotations(): Set<String> = setOf(PreloadMethodTag::class.java.name)
    }

    @Awake
    class PreloadFieldVisitor : ClassVisitor(0) {
        override fun getLifeCycle(): LifeCycle = LifeCycle.INIT
        override fun targetFieldAnnotations(): Set<String> = setOf(PreloadFieldTag::class.java.name)
    }

    @TempDir
    lateinit var tempDir: File

    private class UnfilteredVisitor : ClassVisitor(0) {
        val visited = ArrayList<String>()
        override fun getLifeCycle(): LifeCycle = LifeCycle.ENABLE
        override fun visitStart(clazz: ReflexClass) { clazz.name?.let(visited::add) }
    }

    private class AllowedFullScanVisitor : ClassVisitor(0) {
        override fun getLifeCycle(): LifeCycle = LifeCycle.ENABLE
        override fun allowFullScan(): Boolean = true
    }

    @Test
    fun `unfiltered ClassVisitor logs deduplicated warning unless allowFullScan is overridden`() {
        val jar = packJar("warn.jar", PreloadSampleA::class.java, PreloadSampleB::class.java)
        ClassVisitorHandler.warnedUnfilteredVisitors.clear()
        URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
            PluginContext("WarnGate", "1.0.0", tempDir, jar, cl, Any()).use { ctx ->
                try {
                    ClassVisitorHandler.register(PreloadMethodVisitor(), ctx)
                    ClassVisitorHandler.register(AllowedFullScanVisitor(), ctx)
                    assertFalse(PreloadMethodVisitor::class.java.name in ClassVisitorHandler.warnedUnfilteredVisitors)
                    assertFalse(AllowedFullScanVisitor::class.java.name in ClassVisitorHandler.warnedUnfilteredVisitors)

                    val legacy = UnfilteredVisitor()
                    ClassVisitorHandler.register(legacy, ctx)
                    ClassVisitorHandler.register(UnfilteredVisitor(), ctx)
                    assertTrue(UnfilteredVisitor::class.java.name in ClassVisitorHandler.warnedUnfilteredVisitors)

                    ClassVisitorHandler.injectAll(LifeCycle.ENABLE, ctx)
                    assertTrue(legacy.visited.containsAll(listOf(PreloadSampleA::class.java.name, PreloadSampleB::class.java.name)))
                    ClassVisitorHandler.injectAll(LifeCycle.DISABLE, ctx)
                } finally {
                    BinaryCache.drop(PluginClassIndex.reflexCacheName(ctx))
                    ClassVisitorHandler.warnedUnfilteredVisitors.clear()
                }
            }
        }
    }

    @Test
    fun `ReflexSubsetCache hits with zero JarFile opens merges incrementally self-heals corruption and is thread-safe`() {
        val samples = listOf(PreloadSampleA::class.java, PreloadSampleB::class.java, PreloadSampleC::class.java)
        val jar = packJar("subset.jar", *samples.toTypedArray())
        var cacheName: String? = null
        lateinit var cacheVersion: String
        try {
            // 1. 冷启动解析 A/B -> ACTIVE 落盘 + DISABLE 清理内存
            URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
                PluginContext("SubsetDemo", "1.0.0", tempDir, jar, cl, Any()).use { ctx ->
                    cacheName = PluginClassIndex.reflexCacheName(ctx).also(BinaryCache::drop)
                    cacheVersion = BinaryCache.cacheVersionFor(ctx)
                    val opens = AtomicInteger(0)
                    JarFile(jar).use { jf ->
                        assertNotNull(PluginClassIndex.resolve(PreloadSampleA::class.java.name, ctx) { opens.incrementAndGet(); jf })
                        assertNotNull(PluginClassIndex.resolve(PreloadSampleB::class.java.name, ctx) { opens.incrementAndGet(); jf })
                    }
                    assertEquals(2, opens.get())
                    ClassVisitorHandler.injectAll(LifeCycle.ACTIVE, ctx)
                    ClassVisitorHandler.injectAll(LifeCycle.DISABLE, ctx)
                }
            }

            // 2. 热启动命中 A/B（0 次打开 JarFile），再增量解析 C 并合并落盘
            URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
                PluginContext("SubsetDemo", "1.0.0", tempDir, jar, cl, Any()).use { ctx ->
                    PluginClassIndex.get(ctx)
                    val a = PluginClassIndex.resolve(PreloadSampleA::class.java.name, ctx) { fail("Warm hit must not open JarFile") }
                    val b = PluginClassIndex.resolve(PreloadSampleB::class.java.name, ctx) { fail("Warm hit must not open JarFile") }
                    assertNotNull(a)
                    assertTrue(b!!.structure.fields.single().isAnnotationPresent(PreloadFieldTag::class.java))
                    JarFile(jar).use { jf ->
                        assertNotNull(PluginClassIndex.resolve(PreloadSampleC::class.java.name, ctx) { jf })
                    }
                    PluginClassIndex.flushReflexCache(ctx)
                }
            }

            // 3. 合并后 A/B/C 全命中；保存合法快照用于后续注入负载损坏
            lateinit var validBytes: ByteArray
            URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
                PluginContext("SubsetDemo", "1.0.0", tempDir, jar, cl, Any()).use { ctx ->
                    PluginClassIndex.get(ctx)
                    val resolved = samples.associate { cls ->
                        cls.name to PluginClassIndex.resolve(cls.name, ctx) { fail("Merged warm hit must not open JarFile") }!!
                    }
                    validBytes = ReflexClassMap.serializeToBytes(resolved)
                }
            }

            // 4. 头部损坏与惰性条目负载损坏均自动自愈
            val brokenPayload = validBytes.copyOf().also {
                for (i in (it.size / 2) until it.size) it[i] = 0xFF.toByte()
            }
            for (corrupt in listOf(byteArrayOf(0x7F, 0x00, 0x11), brokenPayload)) {
                BinaryCache.save(cacheName!!, cacheVersion, corrupt)
                URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
                    PluginContext("SubsetDemo", "1.0.0", tempDir, jar, cl, Any()).use { ctx ->
                        val fallbackOpens = AtomicInteger(0)
                        JarFile(jar).use { jf ->
                            assertNotNull(PluginClassIndex.resolve(PreloadSampleC::class.java.name, ctx) { fallbackOpens.incrementAndGet(); jf })
                        }
                        assertEquals(1, fallbackOpens.get())
                        PluginClassIndex.flushReflexCache(ctx)
                    }
                }
                URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
                    PluginContext("SubsetDemo", "1.0.0", tempDir, jar, cl, Any()).use { ctx ->
                        PluginClassIndex.get(ctx)
                        assertNotNull(PluginClassIndex.resolve(PreloadSampleC::class.java.name, ctx) { fail("Healed cache must hit") })
                    }
                }
            }

            // 5. 多线程并发解析一致性
            BinaryCache.drop(cacheName!!)
            URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
                PluginContext("SubsetDemo", "1.0.0", tempDir, jar, cl, Any()).use { ctx ->
                    val pool = Executors.newFixedThreadPool(6)
                    val gate = CountDownLatch(1)
                    val perThread = ConcurrentHashMap<Int, List<ReflexClass>>()
                    try {
                        val futures = (0 until 6).map { tid ->
                            pool.submit {
                                gate.await(5, TimeUnit.SECONDS)
                                JarFile(jar).use { jf ->
                                    perThread[tid] = samples.map { PluginClassIndex.resolve(it.name, ctx) { jf }!! }
                                }
                            }
                        }
                        gate.countDown()
                        futures.forEach { it.get(10, TimeUnit.SECONDS) }
                    } finally {
                        pool.shutdownNow()
                    }
                    val base = perThread.getValue(0)
                    for (tid in 1 until 6) {
                        samples.indices.forEach { idx -> assertSame(base[idx], perThread.getValue(tid)[idx]) }
                    }
                }
            }
        } finally {
            cacheName?.let(BinaryCache::drop)
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `PluginBootstrap preloads filtered visitor targets without running clinit and releases WeakReference`() {
        val targets = listOf(
            PreloadTarget1::class.java, PreloadTarget2::class.java, PreloadTarget3::class.java, PreloadTarget4::class.java,
            PreloadTarget5::class.java, PreloadTarget6::class.java, PreloadTarget7::class.java, PreloadTarget8::class.java,
        )
        val jar = packJar(
            "preload.jar",
            PreloadTargetParam::class.java, PreloadTargetField::class.java, PreloadTargetUnused::class.java,
            *targets.toTypedArray(),
        )
        val localPrefix = "${StartupReflexCacheAndPreloadTest::class.java.name}\$PreloadTarget"
        val defined = Collections.synchronizedSet(HashSet<String>())

        class ChildTargetLoader(url: URL, parent: ClassLoader) : URLClassLoader(arrayOf(url), parent) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name.startsWith(localPrefix)) {
                    synchronized(getClassLoadingLock(name)) {
                        val c = findLoadedClass(name) ?: findClass(name).also { defined += name }
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                return super.loadClass(name, resolve)
            }
        }

        var cacheName: String? = null
        var weakLoader: WeakReference<ClassLoader>? = null
        fun runIsolated() {
            val cl = ChildTargetLoader(jar.toURI().toURL(), javaClass.classLoader)
            weakLoader = WeakReference(cl)
            val ctx = PluginContext("PreloadDemo", "1.0.0", tempDir, jar, cl, Any())
            cacheName = PluginClassIndex.reflexCacheName(ctx)
            try {
                ClassVisitorHandler.register(PreloadMethodVisitor(), ctx)
                ClassVisitorHandler.register(PreloadFieldVisitor(), ctx)
                PluginBootstrap.initContext(ctx)
                TabooLib.lifeCycle(LifeCycle.CONST, ctx)
                flushPreloader()
                targets.forEach { assertTrue(it.name in defined) }
                assertTrue(PreloadTargetParam::class.java.name in defined)
                assertTrue(PreloadTargetField::class.java.name in defined)
                assertFalse(PreloadTargetUnused::class.java.name in defined)
            } finally {
                TabooLib.lifeCycle(LifeCycle.DISABLE, ctx)
                ctx.close()
                cl.close()
            }
        }

        try {
            runIsolated()
            flushPreloader()
            repeat(8) {
                System.gc()
                Thread.sleep(20L)
                if (weakLoader?.get() == null) return@repeat
            }
            assertNull(weakLoader?.get())

            // < 8 快速跳过 & 已关闭上下文立即中止
            defined.clear()
            ChildTargetLoader(jar.toURI().toURL(), javaClass.classLoader).use { cl ->
                PluginContext("SmallSkip", "1.0.0", tempDir, jar, cl, Any()).use { small ->
                    ClassPreloader.preload(small, ClassIndexResolver.indexView(small), targets.take(2).map { it.name })
                }
                val closed = PluginContext("ClosedSkip", "1.0.0", tempDir, jar, cl, Any())
                val view = ClassIndexResolver.indexView(closed)
                closed.close()
                ClassPreloader.preload(closed, view, targets.map { it.name })
                flushPreloader()
                assertTrue(defined.isEmpty())
            }
        } finally {
            cacheName?.let(BinaryCache::drop)
        }
    }

    private fun flushPreloader() {
        val pool = ClassPreloader.executor
        while (pool.queue.isNotEmpty() || pool.activeCount > 0) Thread.sleep(5L)
        (1..pool.corePoolSize.coerceAtLeast(1)).map { pool.submit {} }.forEach { it.get(5, TimeUnit.SECONDS) }
    }

    private fun packJar(name: String, vararg classes: Class<*>): File {
        val jar = File(tempDir, name)
        val writer = ClassIndexWriter()
        JarOutputStream(jar.outputStream()).use { jos ->
            for (cls in classes) {
                val entry = cls.name.replace('.', '/') + ".class"
                val bytes = cls.classLoader.getResourceAsStream(entry)!!.use { it.readBytes() }
                writer.addClass(bytes)
                jos.putNextEntry(JarEntry(entry))
                jos.write(bytes)
                jos.closeEntry()
            }
            jos.putNextEntry(JarEntry(TABOOLIB_INDEX_ENTRY))
            jos.write(writer.toByteArray())
            jos.closeEntry()
        }
        return jar
    }
}

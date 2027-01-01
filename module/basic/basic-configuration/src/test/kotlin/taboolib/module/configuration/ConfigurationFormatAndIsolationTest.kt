package taboolib.module.configuration

import com.electronwill.nightconfig.core.conversion.Converter
import com.electronwill.nightconfig.core.io.ParsingException
import com.electronwill.nightconfig.core.io.WritingException
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.tabooproject.reflex.ReflexClass
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.MissingPluginContextException
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common5.FileWatcher
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ConfigurationFormatAndIsolationTest {

    @TempDir
    lateinit var tempDir: Path

    data class CustomTag(val value: String)

    data class TaggedModel(
        val tag: CustomTag = CustomTag(""),
        val id: UUID = UUID(0, 0),
    )

    enum class Mode { FAST, SAFE }

    object AlphaConfigHolder {
        @Config("config.yml", autoReload = true)
        lateinit var conf: Configuration

        @ConfigNode("server.port", bind = "config.yml")
        var port: Int = 0
    }

    object BetaConfigHolder {
        @Config("config.yml", autoReload = true)
        lateinit var conf: Configuration

        @ConfigNode("server.port", bind = "config.yml")
        var port: Int = 0
    }

    private class FakeTask(val runnable: PlatformExecutor.PlatformRunnable) : PlatformExecutor.PlatformTask {
        var cancelled = false
            private set

        override fun cancel() {
            cancelled = true
        }

        fun runOnce() {
            if (!cancelled) {
                runnable.executor.invoke(this)
            }
        }
    }

    private class FakeExecutor : PlatformExecutor {
        val tasks = mutableListOf<FakeTask>()
        override fun start() {}
        override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
            return FakeTask(runnable).also { tasks.add(it) }
        }
    }

    private class FakePlatformIO(
        override val pluginId: String,
        private val folder: File,
        private val resources: Map<String, String> = emptyMap(),
    ) : PlatformIO {
        override val pluginVersion: String = "1.0.0"
        override val isPrimaryThread: Boolean = true
        override fun <T> server(): T = throw UnsupportedOperationException()
        override fun info(vararg message: Any?) {}
        override fun severe(vararg message: Any?) {}
        override fun warning(vararg message: Any?) {}
        override fun getJarFile(): File = File(folder, "$pluginId.jar")
        override fun getDataFolder(): File = folder
        override fun getPlatformData(): Map<String, Any> = emptyMap()
        override fun releaseResourceFile(source: String, target: String, replace: Boolean): File {
            val out = File(folder, target)
            if (!out.exists() || replace) {
                out.parentFile?.mkdirs()
                out.writeText(resources[source] ?: "", StandardCharsets.UTF_8)
            }
            return out
        }
    }

    private fun newPluginContext(
        id: String,
        resources: Map<String, String> = emptyMap(),
    ): Triple<PluginContext, FakeExecutor, File> {
        val folder = tempDir.resolve(id).toFile().apply { mkdirs() }
        val ctx = PluginContext(id, "1.0.0", folder, null, javaClass.classLoader, Any())
        val exec = FakeExecutor()
        val io = FakePlatformIO(id, folder, resources)
        PlatformFactory.registerService(PlatformExecutor::class.java.name, exec, ctx)
        PlatformFactory.registerService(PlatformIO::class.java.name, io, ctx)
        PlatformFactory.registerAPI(ConfigNodeLoader::class.java.name, ConfigNodeLoader(), ctx)
        return Triple(ctx, exec, folder)
    }

    @Test
    fun testMultiFormatRoundTripNestedNullsAndTypeConversion() {
        val yamlText = """
            title: TabooLib
            count: 42
            ratio: 3.14
            enabled: true
            mode: FAST
            tags:
              - alpha
              - beta
            empty_slot: null
            nested:
              deep:
                message: hello
                numbers:
                  - 1
                  - 2
                  - 3
        """.trimIndent()

        // YAML -> JSON -> TOML -> HOCON -> YAML round-trip
        val yaml = Configuration.loadFromString(yamlText, Type.YAML)
        assertEquals("TabooLib", yaml.getString("title"))
        assertEquals(42, yaml.getInt("count"))
        assertEquals(42L, yaml.getLong("count"))
        assertEquals(3.14, yaml.getDouble("ratio"), 1e-9)
        assertTrue(yaml.getBoolean("enabled"))
        assertEquals(Mode.FAST, yaml.getEnum("mode", Mode::class.java))
        assertNull(yaml["empty_slot"])
        assertEquals(listOf("alpha", "beta"), yaml.getStringList("tags"))
        assertEquals("hello", yaml.getString("nested.deep.message"))

        // Regression for ConfigFile.kt:162: null entry before nested section must NOT stop changeType recursion!
        yaml.changeType(Type.JSON)
        assertEquals(Type.JSON, yaml.type)
        assertEquals(Type.JSON, yaml.getConfigurationSection("nested")!!.type)
        assertEquals(Type.JSON, yaml.getConfigurationSection("nested.deep")!!.type)

        val jsonStr = yaml.saveToString()
        val fromJson = Configuration.loadFromString(jsonStr, Type.JSON)
        assertEquals("TabooLib", fromJson.getString("title"))
        assertEquals("hello", fromJson.getString("nested.deep.message"))

        // Remove null before TOML (TOML spec forbids null values)
        fromJson["empty_slot"] = "non-null"
        fromJson.changeType(Type.TOML)
        val tomlStr = fromJson.saveToString()
        val fromToml = Configuration.loadFromString(tomlStr, Type.TOML)
        assertEquals(42, fromToml.getInt("count"))
        assertEquals("hello", fromToml.getString("nested.deep.message"))
        assertEquals(listOf("alpha", "beta"), fromToml.getStringList("tags"))

        fromToml.changeType(Type.HOCON)
        val hoconStr = fromToml.saveToString()
        val fromHocon = Configuration.loadFromString(hoconStr, Type.HOCON)
        assertEquals("TabooLib", fromHocon.getString("title"))
        assertEquals(3.14, fromHocon.getDouble("ratio"), 1e-9)
        assertEquals("hello", fromHocon.getString("nested.deep.message"))

        fromHocon.changeType(Type.YAML)
        val backToYaml = Configuration.loadFromString(fromHocon.saveToString(), Type.YAML)
        assertEquals("hello", backToYaml.getString("nested.deep.message"))
        assertEquals(listOf(1, 2, 3), backToYaml.getIntegerList("nested.deep.numbers"))

        // Regression for ConfigFile.kt:111: off-stack parse error must throw real parser error, NOT MissingPluginContextException
        assertNull(ScopedContext.currentOrNull())
        val ex = assertThrows(Exception::class.java) {
            Configuration.loadFromString("{broken: [1, 2", Type.JSON)
        }
        assertFalse(ex is MissingPluginContextException, "Parse error was masked by MissingPluginContextException")
    }

    @Test
    fun testLocalDataMultiPluginIsolationAndCloseCleanup() {
        val (ctxA, execA, folderA) = newPluginContext("LocalDataA")
        val (ctxB, execB, folderB) = newPluginContext("LocalDataB")
        try {
            val confA = ScopedContext.callWith(ctxA) {
                createTempData("storage.yml", saveTime = 100L).apply {
                    this["owner"] = "Alpha"
                    this["score"] = 100
                }
            }
            val confB = ScopedContext.callWith(ctxB) {
                createTempData("storage.yml", saveTime = 100L).apply {
                    this["owner"] = "Beta"
                    this["score"] = 200
                }
            }

            assertNotSame(confA, confB)
            assertEquals("Alpha", confA.getString("owner"))
            assertEquals("Beta", confB.getString("owner"))
            assertEquals(1, execA.tasks.size)
            assertEquals(1, execB.tasks.size)

            // Same path in same plugin returns cached instance
            assertSame(confA, ScopedContext.callWith(ctxA) { createTempData("storage.yml") })

            // Unload Plugin A: cancels A's periodic save task, flushes A's file, leaves B untouched
            ctxA.close()
            assertTrue(execA.tasks.single().cancelled)
            assertFalse(execB.tasks.single().cancelled)

            val savedA = Configuration.loadFromFile(File(folderA, "storage.yml"))
            assertEquals("Alpha", savedA.getString("owner"))
            assertEquals(100, savedA.getInt("score"))

            // Trigger B's save task and verify B still persists properly
            execB.tasks.single().runOnce()
            val savedB = Configuration.loadFromFile(File(folderB, "storage.yml"))
            assertEquals("Beta", savedB.getString("owner"))
            assertEquals(200, savedB.getInt("score"))
        } finally {
            ctxA.close()
            ctxB.close()
        }
    }

    @Test
    fun testConverterRegistryMultiPluginIsolationAndUnloadCleanup() {
        val (ctxA, _, _) = newPluginContext("ConvPluginA")
        val (ctxB, _, _) = newPluginContext("ConvPluginB")
        try {
            val converterA = object : Converter<CustomTag, String> {
                override fun convertToField(value: String): CustomTag = CustomTag("A:$value")
                override fun convertFromField(value: CustomTag): String = value.value.removePrefix("A:")
            }
            val converterB = object : Converter<CustomTag, String> {
                override fun convertToField(value: String): CustomTag = CustomTag("B:$value")
                override fun convertFromField(value: CustomTag): String = value.value.removePrefix("B:")
            }
            val fixedUuid = UUID.fromString("11111111-1111-1111-1111-111111111111")
            val overrideUuidA = object : Converter<UUID, String> {
                override fun convertToField(value: String): UUID = fixedUuid
                override fun convertFromField(value: UUID): String = "OVERRIDE_A"
            }

            ScopedContext.runWith(ctxA) {
                ConverterRegistry.register(CustomTag::class.java, converterA)
                ConverterRegistry.register(UUID::class.java, overrideUuidA)
            }
            ScopedContext.runWith(ctxB) {
                ConverterRegistry.register(CustomTag::class.java, converterB)
            }

            val sampleUuid = UUID.fromString("22222222-2222-2222-2222-222222222222")
            val rawSection = Configuration.loadFromString(
                """
                tag: hello
                id: $sampleUuid
                """.trimIndent(),
                Type.YAML
            )

            // Deserialize in Plugin A: uses A's CustomTag converter and A's UUID override
            val modelA = ScopedContext.callWith(ctxA) {
                Configuration.deserialize<TaggedModel>(rawSection)
            }
            assertEquals(CustomTag("A:hello"), modelA.tag)
            assertEquals(fixedUuid, modelA.id)

            // Deserialize in Plugin B: uses B's CustomTag converter and default UUIDConverter
            val modelB = ScopedContext.callWith(ctxB) {
                Configuration.deserialize<TaggedModel>(rawSection)
            }
            assertEquals(CustomTag("B:hello"), modelB.tag)
            assertEquals(sampleUuid, modelB.id)

            // Close Plugin A: A's custom converters are cleared, Plugin B remains intact
            ctxA.close()
            ScopedContext.runWith(ctxB) {
                assertSame(converterB, ConverterRegistry.getConverter<CustomTag>(CustomTag::class.java))
                val modelB2 = Configuration.deserialize<TaggedModel>(rawSection)
                assertEquals(CustomTag("B:hello"), modelB2.tag)
                assertEquals(sampleUuid, modelB2.id)
            }
            // Off-stack has no CustomTag converter (A did not leak into fallbackConverters)
            assertFalse(ConverterRegistry.hasConverter(CustomTag::class.java))
        } finally {
            ctxA.close()
            ctxB.close()
        }
    }

    @Test
    fun testConfigLoaderAutoReloadOwnerContextIsolationAndUnloadCleanup() {
        val (ctxA, _, folderA) = newPluginContext(
            "CfgPluginA",
            mapOf("config.yml" to "server:\n  port: 8081\n")
        )
        val (ctxB, _, folderB) = newPluginContext(
            "CfgPluginB",
            mapOf("config.yml" to "server:\n  port: 9091\n")
        )
        try {
            val loader = ConfigLoader()
            val alphaClass = ReflexClass.of(AlphaConfigHolder::class.java)
            val betaClass = ReflexClass.of(BetaConfigHolder::class.java)

            ScopedContext.runWith(ctxA) {
                loader.visit(alphaClass.getField("conf"), alphaClass)
                PlatformFactory.getAPI<ConfigNodeLoader>(ConfigNodeLoader::class.java.name, ctxA)
                    .visit(alphaClass.getField("port"), alphaClass)
            }
            ScopedContext.runWith(ctxB) {
                loader.visit(betaClass.getField("conf"), betaClass)
                PlatformFactory.getAPI<ConfigNodeLoader>(ConfigNodeLoader::class.java.name, ctxB)
                    .visit(betaClass.getField("port"), betaClass)
            }

            assertEquals(8081, AlphaConfigHolder.port)
            assertEquals(9091, BetaConfigHolder.port)
            assertNotSame(ConfigLoader.filesFor(ctxA)["config.yml"], ConfigLoader.filesFor(ctxB)["config.yml"])

            // Register user onReload callbacks under each plugin's context
            val observedCtxA = mutableListOf<String>()
            val observedCtxB = mutableListOf<String>()
            ScopedContext.runWith(ctxA) {
                AlphaConfigHolder.conf.onReload {
                    observedCtxA.add(ScopedContext.require("reloadA").pluginId)
                }
            }
            ScopedContext.runWith(ctxB) {
                BetaConfigHolder.conf.onReload {
                    observedCtxB.add(ScopedContext.require("reloadB").pluginId)
                }
            }

            // Modify A's config file on disk and trigger reload FROM Plugin B's context!
            File(folderA, "config.yml").writeText("server:\n  port: 8082\n", StandardCharsets.UTF_8)
            ScopedContext.runWith(ctxB) {
                AlphaConfigHolder.conf.reload()
            }
            assertEquals(8082, AlphaConfigHolder.port)
            assertEquals(listOf("CfgPluginA"), observedCtxA)
            assertTrue(observedCtxB.isEmpty())

            // Trigger reload from off-stack thread: still runs under CfgPluginA
            File(folderA, "config.yml").writeText("server:\n  port: 8083\n", StandardCharsets.UTF_8)
            assertNull(ScopedContext.currentOrNull())
            AlphaConfigHolder.conf.reload()
            assertEquals(8083, AlphaConfigHolder.port)
            assertEquals(listOf("CfgPluginA", "CfgPluginA"), observedCtxA)

            // Unload Plugin A: listener & reload callbacks removed, no leak, Plugin B still reloads cleanly
            ctxA.close()
            observedCtxA.clear()
            File(folderA, "config.yml").writeText("server:\n  port: 8084\n", StandardCharsets.UTF_8)
            AlphaConfigHolder.conf.reload()
            assertTrue(observedCtxA.isEmpty(), "Closed plugin's onReload callback must not run after close()")
            assertEquals(8083, AlphaConfigHolder.port, "Closed plugin's @ConfigNode must not update after close()")

            // Plugin B remains completely operational
            File(folderB, "config.yml").writeText("server:\n  port: 9092\n", StandardCharsets.UTF_8)
            BetaConfigHolder.conf.reload()
            assertEquals(9092, BetaConfigHolder.port)
            assertEquals(listOf("CfgPluginB"), observedCtxB)
        } finally {
            ctxA.close()
            ctxB.close()
            FileWatcher.INSTANCE.removeListener(File(folderA, "config.yml"))
            FileWatcher.INSTANCE.removeListener(File(folderB, "config.yml"))
        }
    }

    @Test
    fun testHighConcurrencyLoadFromFileZeroPhantomCleanableContention() {
        val dir = tempDir.resolve("concurrent-yaml").toFile().apply { mkdirs() }
        val fileCount = 32
        val files = (0 until fileCount).map { idx ->
            val file = File(dir, "cfg-$idx.yml")
            val content = when {
                idx == 0 -> {
                    // 精确覆盖 32,768 字节分块边界
                    val prefix = "# 边界测试\nid: $idx\ntitle: \"开拓者-$idx\"\npayload: \""
                    val suffix = "\"\n"
                    val padLen = 32768 - prefix.toByteArray(StandardCharsets.UTF_8).size - suffix.toByteArray(StandardCharsets.UTF_8).size
                    prefix + "x".repeat(padLen) + suffix
                }
                idx == 1 -> {
                    // 覆盖 > 32KB 多分块大配置文件（~75KB）
                    buildString(80_000) {
                        appendLine("# 多分块大文件")
                        appendLine("id: $idx")
                        appendLine("title: \"开拓者-$idx\"")
                        appendLine("items:")
                        repeat(1200) { n ->
                            appendLine("  item_$n: \"value_${n}_中文条目描述信息\"")
                        }
                    }
                }
                else -> {
                    buildString {
                        appendLine("# 配置文件 $idx")
                        appendLine("id: $idx")
                        appendLine("title: \"开拓者-$idx\"")
                        appendLine("nested:")
                        appendLine("  weight: ${idx * 10 + 7}")
                        appendLine("  tags:")
                        appendLine("    - alpha-$idx")
                        appendLine("    - beta-$idx")
                    }
                }
            }
            file.writeText(content, StandardCharsets.UTF_8)
            if (idx == 0) {
                assertEquals(32768L, file.length(), "File 0 must be exact 32KB boundary")
            }
            file
        }

        // 预热一次解析器与类加载，排除首次 <clinit> 干扰 JFR 采样
        assertEquals("开拓者-0", Configuration.loadFromFile(files[0]).getString("title"))

        val threadCount = 192
        val roundsPerThread = 16
        val barrier = CyclicBarrier(threadCount)
        val done = CountDownLatch(threadCount)
        val failures = CopyOnWriteArrayList<Throwable>()
        val jfrDump = tempDir.resolve("config-load-monitor.jfr")

        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            // 预热线程池各工作线程的一次性 JDK 路径缓冲缓存（sun.nio.fs.NativeBuffers），以精确测量稳态并发读取锁竞争
            val warmBarrier = CyclicBarrier(threadCount)
            val warmDone = CountDownLatch(threadCount)
            repeat(threadCount) { tid ->
                pool.execute {
                    try {
                        warmBarrier.await(30, TimeUnit.SECONDS)
                        Configuration.loadFromFile(files[tid % fileCount])
                    } finally {
                        warmDone.countDown()
                    }
                }
            }
            assertTrue(warmDone.await(30, TimeUnit.SECONDS), "Warmup timed out")

            Recording().use { recording ->
                recording.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ZERO).withStackTrace()
                recording.start()

                repeat(threadCount) { tid ->
                    pool.execute {
                        try {
                            barrier.await(30, TimeUnit.SECONDS)
                            for (r in 0 until roundsPerThread) {
                                val idx = (tid + r) % fileCount
                                val conf = Configuration.loadFromFile(files[idx])
                                assertEquals(idx, conf.getInt("id"))
                                assertEquals("开拓者-$idx", conf.getString("title"))
                                if (idx >= 2) {
                                    assertEquals(idx * 10 + 7, conf.getInt("nested.weight"))
                                    assertEquals(listOf("alpha-$idx", "beta-$idx"), conf.getStringList("nested.tags"))
                                } else if (idx == 1) {
                                    assertEquals("value_1199_中文条目描述信息", conf.getString("items.item_1199"))
                                }
                            }
                        } catch (t: Throwable) {
                            failures.add(t)
                        } finally {
                            done.countDown()
                        }
                    }
                }

                assertTrue(done.await(60, TimeUnit.SECONDS), "Concurrent loadFromFile timed out")
                recording.stop()
                recording.dump(jfrDump)
            }
        } finally {
            pool.shutdownNow()
        }

        assertTrue(failures.isEmpty(), "Concurrent loadFromFile failures: $failures")

        val cleanerContention = RecordingFile.readAllEvents(jfrDump).filter { event ->
            val monitorClass = event.getClass("monitorClass")?.name.orEmpty()
            if (!monitorClass.contains("PhantomCleanable") && !monitorClass.contains("CleanerImpl") && !monitorClass.contains("FileCleanable")) {
                return@filter false
            }
            val frames = event.stackTrace?.frames.orEmpty()
            frames.any { frame ->
                val cls = frame.method?.type?.name.orEmpty()
                cls == ConfigFile::class.java.name || cls == Configuration::class.java.name
            }
        }
        assertEquals(
            0,
            cleanerContention.size,
            "Expected 0 PhantomCleanable monitor contentions from ConfigFile.loadFromFile, found: $cleanerContention"
        )
    }

    @Test
    fun testLoadFromFileEncodingBomInterruptAndFailureBackupCompatibility() {
        val dir = tempDir.resolve("encoding-and-errors").toFile().apply { mkdirs() }

        // 1. 空文件（0 字节）
        val emptyYaml = File(dir, "empty.yml").apply { writeBytes(ByteArray(0)) }
        assertTrue(Configuration.loadFromFile(emptyYaml).getKeys(false).isEmpty())

        // 2. UTF-8 BOM (EF BB BF) 跨 YAML / JSON / TOML
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val bomYaml = File(dir, "bom.yml").apply {
            writeBytes(utf8Bom + "greeting: \"你好，开拓者\"\ncount: 42\n".toByteArray(StandardCharsets.UTF_8))
        }
        val parsedBomYaml = Configuration.loadFromFile(bomYaml)
        assertEquals("你好，开拓者", parsedBomYaml.getString("greeting"))
        assertEquals(42, parsedBomYaml.getInt("count"))

        val bomJson = File(dir, "bom.json").apply {
            writeBytes(utf8Bom + "{\"greeting\":\"你好JSON\",\"count\":7}".toByteArray(StandardCharsets.UTF_8))
        }
        val parsedBomJson = Configuration.loadFromFile(bomJson)
        assertEquals("你好JSON", parsedBomJson.getString("greeting"))
        assertEquals(7, parsedBomJson.getInt("count"))

        // 3. UTF-16BE BOM (FE FF) 与 UTF-16LE BOM (FF FE)
        val utf16BeFile = File(dir, "utf16be.yml").apply {
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0xFE.toByte(), 0xFF.toByte()))
            out.write("name: \"十六位大端\"\nlevel: 9\n".toByteArray(StandardCharsets.UTF_16BE))
            writeBytes(out.toByteArray())
        }
        assertEquals("十六位大端", Configuration.loadFromFile(utf16BeFile).getString("name"))
        assertEquals(9, Configuration.loadFromFile(utf16BeFile).getInt("level"))

        val utf16LeFile = File(dir, "utf16le.yml").apply {
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
            out.write("name: \"十六位小端\"\nlevel: 11\n".toByteArray(StandardCharsets.UTF_16LE))
            writeBytes(out.toByteArray())
        }
        assertEquals("十六位小端", Configuration.loadFromFile(utf16LeFile).getString("name"))
        assertEquals(11, Configuration.loadFromFile(utf16LeFile).getInt("level"))

        // 4. 线程带中断标记调用 loadFromFile：正常完成读取且不吞掉线程原有的 interrupt 标记
        Thread.currentThread().interrupt()
        try {
            val loadedWhileInterrupted = Configuration.loadFromFile(bomYaml)
            assertEquals("你好，开拓者", loadedWhileInterrupted.getString("greeting"))
            assertTrue(Thread.currentThread().isInterrupted, "Interrupt flag must be preserved")
        } finally {
            Thread.interrupted()
        }

        // 5. 失败注入：非法 YAML 语法触发 .bak 备份并抛出 ParsingException
        val brokenContent = "valid: 1\nbroken: [unclosed\n"
        val brokenFile = File(dir, "broken.yml").apply { writeText(brokenContent, StandardCharsets.UTF_8) }
        assertThrows(ParsingException::class.java) {
            Configuration.loadFromFile(brokenFile)
        }
        val backups = dir.listFiles { f -> f.name.startsWith("broken.yml_") && f.name.endsWith(".bak") }.orEmpty()
        assertEquals(1, backups.size, "Malformed YAML must create a .bak backup file")
        assertEquals(brokenContent, backups.single().readText(StandardCharsets.UTF_8))

        // 6. 失败注入：缺失的 .bak 文件直接抛出 WritingException(NoSuchFileException)，缺失的 .yml 抛出异常
        val missingBak = File(dir, "missing.bak")
        val bakEx = assertThrows(WritingException::class.java) {
            Configuration.loadFromFile(missingBak, Type.YAML)
        }
        assertNotNull(bakEx.cause)
        assertThrows(Exception::class.java) {
            Configuration.loadFromFile(File(dir, "missing.yml"))
        }
    }

    @Test
    fun testLoadFromOtherInMemoryDeepCopyAndFallback() {
        val yaml = """
            # 顶层注释
            nested:
              # 字段注释
              count: 42
              ratio: 3.5
              flag: true
              tags:
                - alpha
                - beta
              items:
                - id: a
                  val: 1
                - id: b
                  val: 2
        """.trimIndent()
        val srcYaml = Configuration.loadFromString(yaml, Type.YAML)

        // YAML -> YAML 保留注释、类型、嵌套结构，且深拷贝隔离写操作
        val copiedYaml = Configuration.loadFromOther(srcYaml, Type.YAML)
        assertEquals(42, copiedYaml.getInt("nested.count"))
        assertEquals(3.5, copiedYaml.getDouble("nested.ratio"))
        assertEquals(true, copiedYaml.getBoolean("nested.flag"))
        assertEquals(listOf("alpha", "beta"), copiedYaml.getStringList("nested.tags"))
        assertEquals(listOf("顶层注释"), copiedYaml.getComments("nested"))
        assertEquals(listOf("字段注释"), copiedYaml.getComments("nested.count"))
        copiedYaml["nested.count"] = 99
        copiedYaml["nested.tags"] = listOf("mutated")
        assertEquals(42, srcYaml.getInt("nested.count"))
        assertEquals(listOf("alpha", "beta"), srcYaml.getStringList("nested.tags"))

        // JSON ConfigSection -> JSON Configuration（模拟 CustomTask/CustomTemplate agent-structure 场景）
        val srcJson = Configuration.loadFromString(
            """{"agent":{"accept":[{"type":"msg","data":{"text":"你好","n":3,"empty":null,"a.b":7}}]}}""",
            Type.JSON
        )
        val section = srcJson.getConfigurationSection("agent")!!
        val copiedJson = Configuration.loadFromOther(section, Type.JSON)
        val accept = copiedJson.getMapList("accept")
        assertEquals(1, accept.size)
        assertEquals("msg", accept[0]["type"])
        val data = accept[0]["data"] as Map<*, *>
        assertEquals("你好", data["text"])
        assertEquals(3, data["n"])
        assertTrue(data.containsKey("empty"))
        assertEquals(7, data["a.b"])
        assertEquals(section.getMapList("accept"), accept)
        assertEquals(section.toString(), copiedJson.toString())

        // 非 ConfigSection 对象回退到 saveToString() / toString()
        val withSaveToString = object {
            @Suppress("unused")
            fun saveToString(): String = "k: from_save\n"
        }
        assertEquals("from_save", Configuration.loadFromOther(withSaveToString, Type.YAML).getString("k"))

        val withToString = object {
            override fun toString(): String = """{"k":"from_toString"}"""
        }
        assertEquals("from_toString", Configuration.loadFromOther(withToString, Type.JSON).getString("k"))
    }

    @Test
    fun testYamlParserReuseHandlesAnchorsBomConcurrentAndErrorRecovery() {
        // 1. 解析失败后同线程后续解析不受污染
        assertThrows(ParsingException::class.java) {
            Configuration.loadFromString("broken: [1, 2", Type.YAML)
        }
        val afterError = Configuration.loadFromString("\uFEFFok: true\nvalue: 123\n", Type.YAML)
        assertTrue(afterError.getBoolean("ok"))
        assertEquals(123, afterError.getInt("value"))

        // 2. 锚点引用与多线程并发复用互不干扰
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..32).map { idx ->
                pool.submit {
                    val text = """
                        base: &b
                          v: $idx
                        ref: *b
                        text: "plain_\u4f60\u597d_$idx"
                        plain: "ascii_only_$idx"
                    """.trimIndent()
                    val conf = Configuration.loadFromString(text, Type.YAML)
                    assertEquals(idx, conf.getInt("base.v"))
                    assertEquals(idx, conf.getInt("ref.v"))
                    assertEquals("plain_你好_$idx", conf.getString("text"))
                    assertEquals("ascii_only_$idx", conf.getString("plain"))
                }
            }
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}

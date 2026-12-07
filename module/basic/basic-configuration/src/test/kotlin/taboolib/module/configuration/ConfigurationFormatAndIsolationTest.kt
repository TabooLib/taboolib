package taboolib.module.configuration

import com.electronwill.nightconfig.core.conversion.Converter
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
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.UUID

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
}

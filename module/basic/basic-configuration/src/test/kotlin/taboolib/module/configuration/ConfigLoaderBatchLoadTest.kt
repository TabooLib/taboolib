package taboolib.module.configuration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.tabooproject.reflex.index.ClassIndexWriter
import taboolib.common.BinaryCache
import taboolib.common.LifeCycle
import taboolib.common.inject.ClassVisitorHandler
import taboolib.common.io.PluginClassIndex
import taboolib.common.io.TABOOLIB_INDEX_ENTRY
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.PluginContext
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

@Suppress("DEPRECATION")
class ConfigLoaderBatchLoadTest {

    @TempDir
    lateinit var tempDir: Path

    object MultiConfigFixture {
        @Config("alpha.yml")
        lateinit var alpha: Configuration

        @Config("gamma.toml")
        lateinit var gamma: Configuration

        @Config(value = "alias1.yml", target = "shared.yml")
        lateinit var sharedAlias1: Configuration

        @Config(value = "alias2.yml", target = "shared.yml")
        lateinit var sharedAlias2: Configuration

        @Config("from-jar.yml")
        lateinit var fromJar: Configuration

        @Config("single.yml", concurrent = false)
        lateinit var nonConcurrent: Configuration

        @Config("secured.yml")
        lateinit var secured: SecuredFile

        @ConfigNode("alpha.port", bind = "alpha.yml")
        var alphaPort: Int = 0
    }

    object BrokenConfigFixture {
        @Config("good1.yml")
        lateinit var good1: Configuration

        @Config("broken.yml")
        var broken: Configuration? = null

        @Config("good2.yml")
        lateinit var good2: Configuration
    }

    @Test
    fun `visitAll batch loads existing configs in parallel isolates aliases and preserves full INIT pipeline`() {
        val folder = tempDir.resolve("main").toFile().apply { mkdirs() }
        val alphaFile = File(folder, "alpha.yml").apply { writeText("alpha:\n  port: 25565\n") }
        File(folder, "gamma.toml").writeText("[database]\npool = 16\n")
        File(folder, "shared.yml").writeText("shared:\n  mode: isolated\n")
        File(folder, "single.yml").writeText("serial: true\n")
        File(folder, "secured.yml").writeText("legacy: true\n")

        withContext("BatchMain", folder, MultiConfigFixture::class.java, mapOf("from-jar.yml" to "from_jar: 42\n")) { ctx ->
            var visitAllSize = 0
            ClassVisitorHandler.register(object : taboolib.common.inject.ClassVisitor(0), taboolib.common.inject.BatchClassVisitor {
                override fun getLifeCycle(): LifeCycle = LifeCycle.INIT
                override fun targetFieldAnnotations(): Set<String> = setOf(Config::class.java.name)
                override fun visitAll(classes: List<org.tabooproject.reflex.ReflexClass>, visit: (org.tabooproject.reflex.ReflexClass) -> Unit) {
                    visitAllSize = classes.size
                    classes.forEach(visit)
                }
            }, ctx)
            ClassVisitorHandler.register(ConfigLoader(), ctx)
            ClassVisitorHandler.register(ConfigNodeLoader(), ctx)

            ClassVisitorHandler.injectAll(LifeCycle.INIT, ctx)
            assertEquals(1, visitAllSize)
            assertEquals(25565, MultiConfigFixture.alpha.getInt("alpha.port"))
            assertEquals(25565, MultiConfigFixture.alphaPort)
            assertEquals(16, MultiConfigFixture.gamma.getInt("database.pool"))
            assertEquals(42, MultiConfigFixture.fromJar.getInt("from_jar"))
            assertTrue(MultiConfigFixture.nonConcurrent.getBoolean("serial"))
            assertTrue(MultiConfigFixture.secured.getBoolean("legacy"))

            assertNotSame(MultiConfigFixture.sharedAlias1, MultiConfigFixture.sharedAlias2)
            MultiConfigFixture.sharedAlias1["shared.mode"] = "mutated"
            assertEquals("isolated", MultiConfigFixture.sharedAlias2.getString("shared.mode"))

            alphaFile.writeText("alpha:\n  port: 99999\n")
            MultiConfigFixture.alpha.reload()
            assertEquals(99999, MultiConfigFixture.alphaPort)
        }
    }

    @Test
    fun `broken yaml in batch load creates single bak and does not block sibling configs`() {
        val folder = tempDir.resolve("broken").toFile().apply { mkdirs() }
        File(folder, "good1.yml").writeText("ok: 1\n")
        File(folder, "broken.yml").writeText("bad: [unclosed\n")
        File(folder, "good2.yml").writeText("ok: 2\n")

        withContext("BatchBroken", folder, BrokenConfigFixture::class.java) { ctx ->
            ClassVisitorHandler.register(ConfigLoader(), ctx)
            ClassVisitorHandler.injectAll(LifeCycle.INIT, ctx)
            assertEquals(1, BrokenConfigFixture.good1.getInt("ok"))
            assertEquals(2, BrokenConfigFixture.good2.getInt("ok"))
            assertEquals(1, folder.listFiles()!!.count { it.extension == "bak" })
            assertNotNull(ConfigLoader.filesFor(ctx)["good1.yml"])
            assertNotNull(ConfigLoader.filesFor(ctx)["good2.yml"])
        }
    }

    private fun withContext(
        id: String,
        folder: File,
        fixture: Class<*>,
        resources: Map<String, String> = emptyMap(),
        block: (PluginContext) -> Unit,
    ) {
        val jar = File(tempDir.toFile(), "$id.jar")
        val entry = fixture.name.replace('.', '/') + ".class"
        val bytes = fixture.classLoader.getResourceAsStream(entry)!!.use { it.readBytes() }
        val writer = ClassIndexWriter().apply { addClass(bytes) }
        JarOutputStream(jar.outputStream()).use { jos ->
            jos.putNextEntry(JarEntry(entry)); jos.write(bytes); jos.closeEntry()
            jos.putNextEntry(JarEntry(TABOOLIB_INDEX_ENTRY)); jos.write(writer.toByteArray()); jos.closeEntry()
        }
        URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
            val ctx = PluginContext(id, "1.0.0", folder, jar, cl, Any())
            val cacheName = PluginClassIndex.reflexCacheName(ctx)
            PlatformFactory.registerService(PlatformExecutor::class.java.name, object : PlatformExecutor {
                override fun start() {}
                override fun submit(runnable: PlatformExecutor.PlatformRunnable) = object : PlatformExecutor.PlatformTask {
                    override fun cancel() {}
                }
            }, ctx)
            PlatformFactory.registerService(PlatformIO::class.java.name, object : PlatformIO {
                override val pluginId: String = id
                override val pluginVersion: String = "1.0.0"
                override val isPrimaryThread: Boolean = true
                override fun <T> server(): T = throw UnsupportedOperationException()
                override fun info(vararg message: Any?) {}
                override fun severe(vararg message: Any?) {}
                override fun warning(vararg message: Any?) {}
                override fun getJarFile(): File = jar
                override fun getDataFolder(): File = folder
                override fun getPlatformData(): Map<String, Any> = emptyMap()
                override fun releaseResourceFile(source: String, target: String, replace: Boolean): File {
                    val out = File(folder, target)
                    if (!out.exists() || replace) {
                        out.parentFile?.mkdirs()
                        out.writeText(resources[source] ?: "")
                    }
                    return out
                }
            }, ctx)
            try {
                block(ctx)
                ClassVisitorHandler.injectAll(LifeCycle.DISABLE, ctx)
            } finally {
                ctx.close()
                BinaryCache.drop(cacheName)
            }
        }
    }
}

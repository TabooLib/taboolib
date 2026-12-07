package taboolib.common.light

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.LifeCycle
import taboolib.common.runtime.PluginContext
import java.io.File

class LightPluginContainerTest {

    @TempDir
    lateinit var tempDir: File

    private val platform = FakePlatform()
    private val hosts = ArrayList<PluginContext>()
    private lateinit var dir: File
    private lateinit var host: PluginContext
    private lateinit var container: LightPluginContainer

    private val stagingDir: File
        get() = File(dir, ".runtime")

    private fun host(stage: LifeCycle = LifeCycle.ACTIVE): PluginContext = newHost(platform, tempDir, stage).also { hosts += it }

    private fun assertAllSuccess(results: List<LightPluginResult>) {
        assertTrue(results.all { it.success }, results.joinToString("\n") { "${it.id}: ${it.message}" })
    }

    @BeforeEach
    fun setUp() {
        dir = File(tempDir, "light")
        host = host()
        container = LightPluginContainer(host, dir)
    }

    @AfterEach
    fun tearDown() {
        container.close()
        hosts.forEach { it.close() }
    }

    @Test
    fun `discoverJars lists visible jar files sorted case-insensitively`() {
        writeJar(File(dir, "B.jar"))
        writeJar(File(dir, "a.JAR"))
        writeJar(File(dir, ".hidden.jar"))
        File(dir, "readme.txt").writeText("x")
        File(dir, "folder.jar").mkdirs()

        assertEquals(listOf("a.JAR", "B.jar"), container.discoverJars().map { it.name })
    }

    @Test
    fun `loadAll mounts plugins in dependency order and drives the full lifecycle`() {
        pluginJar(dir, "child", depend = listOf("base"))
        pluginJar(dir, "base")
        pluginJar(dir, "addon", softDepend = listOf("child"))

        assertAllSuccess(container.loadAll())

        assertEquals(listOf("base", "child", "addon"), container.list().map { it.id })
        assertEquals(listOf("CONST", "INIT", "LOAD", "ENABLE", "ACTIVE").map { "$it:base" }, platform.events.filter { it.endsWith(":base") })
        val base = container.get("BASE")!!
        assertTrue(base.isActive)
        assertSame(host, base.context.parent)
        assertEquals(File(dir, "base"), base.dataFolder)
        assertEquals(stagingDir, base.stagedJar.parentFile)
        assertNotEquals(base.sourceJar, base.stagedJar)
        assertTrue(base.stagedJar.isFile)
        // 已加载的轻插件不会被重复加载
        assertTrue(container.loadAll().isEmpty())
    }

    @Test
    fun `activation is scheduled when the host is not active yet`() {
        val pendingHost = host(LifeCycle.ENABLE)
        LightPluginContainer(pendingHost, File(tempDir, "pending")).use { pending ->
            pluginJar(pending.directory, "late")
            assertTrue(pending.load(File("late")).success)
        }

        assertTrue("SCHEDULE:late" in platform.events, platform.events.toString())
        assertFalse("ACTIVE:late" in platform.events, platform.events.toString())
    }

    @Test
    fun `load resolves bare names and rejects duplicates missing jars and missing dependencies`() {
        pluginJar(dir, "base")
        pluginJar(dir, "child", depend = listOf("base"))

        val missingDep = container.load(File("child"))
        assertFalse(missingDep.success)
        assertTrue(missingDep.message.contains("missing required plugin(s): base"), missingDep.message)

        assertTrue(container.load(File("base")).success)
        val duplicate = container.load(File(dir, "base.jar"))
        assertFalse(duplicate.success)
        assertTrue(duplicate.message.contains("already loaded"), duplicate.message)

        assertTrue(container.load(File("child.jar")).success)

        val notFound = container.load(File("ghost"))
        assertFalse(notFound.success)
        assertTrue(notFound.message.contains("not found"), notFound.message)
    }

    @Test
    fun `native platform plugins satisfy hard dependencies`() {
        platform.nativePlugins += "Vault"
        pluginJar(dir, "eco", depend = listOf("vault"))

        assertTrue(container.load(File("eco")).success)
    }

    @Test
    fun `loadAll reports duplicate ids and keeps the first one`() {
        pluginJar(dir, "dup")
        pluginJar(dir, "dup", fileName = "dup-copy.jar")

        val results = container.loadAll()

        assertEquals(1, results.count { it.success })
        assertTrue(results.single { !it.success }.message.contains("Duplicate light plugin id 'dup'"))
        assertEquals("dup-copy.jar", container.get("dup")!!.sourceJar.name)
    }

    @Test
    fun `unload is refused while hard dependents are active`() {
        pluginJar(dir, "base")
        pluginJar(dir, "child", depend = listOf("base"))
        assertAllSuccess(container.loadAll())
        val child = container.get("child")!!

        val blocked = container.unload("base")
        assertFalse(blocked.success)
        assertTrue(blocked.message.contains("child"), blocked.message)

        assertTrue(container.unload("child").success)
        assertFalse(child.isActive)
        assertFalse(child.stagedJar.exists())
        assertTrue(container.unload("base").success)
        assertTrue(container.list().isEmpty())
        assertFalse(container.unload("base").success)
        assertEquals(listOf("DISABLE:child", "DISABLE:base"), platform.toggles().filter { it.startsWith("DISABLE") })
    }

    @Test
    fun `reload picks up the new jar and cascades to dependents only`() {
        pluginJar(dir, "base")
        pluginJar(dir, "child", depend = listOf("base"))
        pluginJar(dir, "other")
        assertAllSuccess(container.loadAll())
        val oldBase = container.get("base")!!
        val oldChild = container.get("child")!!
        val other = container.get("other")!!

        // 源 JAR 未被类加载器锁定，可在加载期间直接覆盖
        pluginJar(dir, "base", version = "2.0.0")
        platform.events.clear()
        val result = container.reload("base")

        assertTrue(result.success, result.message)
        assertTrue(result.message.contains("v2.0.0") && result.message.contains("cascaded 1 dependent"), result.message)
        assertEquals(listOf("DISABLE:child", "DISABLE:base", "ENABLE:base", "ENABLE:child"), platform.toggles())
        val newBase = container.get("base")!!
        assertEquals("2.0.0", newBase.version)
        assertNotSame(oldBase.classLoader, newBase.classLoader)
        assertFalse(oldBase.stagedJar.exists())
        assertFalse(oldChild.stagedJar.exists())
        assertSame(other, container.get("other"))
        assertEquals(listOf("base", "child", "other").sorted(), container.list().map { it.id }.sorted())
    }

    @Test
    fun `reload still succeeds when a dependent fails to come back`() {
        pluginJar(dir, "base")
        pluginJar(dir, "child", depend = listOf("base"))
        assertAllSuccess(container.loadAll())

        platform.failOnEnable += "child"
        val result = container.reload("base")

        assertTrue(result.success, result.message)
        assertTrue(result.message.contains("dependent reload failed") && result.message.contains("child"), result.message)
        assertNull(container.get("child"))
    }

    @Test
    fun `reload fails when the source jar is gone and takes dependents down with it`() {
        pluginJar(dir, "base")
        pluginJar(dir, "child", depend = listOf("base"))
        assertAllSuccess(container.loadAll())

        assertTrue(File(dir, "base.jar").delete())
        val result = container.reload("base")

        assertFalse(result.success)
        assertTrue(result.message.startsWith("Failed to reload light plugin 'base'"), result.message)
        assertTrue(container.list().isEmpty())
        assertFalse(container.reload("base").success)
    }

    @Test
    fun `startup exception rolls back without leaving staged copies`() {
        platform.failOnEnable += "bad"
        pluginJar(dir, "bad")

        val result = container.load(File("bad"))

        assertFalse(result.success)
        assertEquals("boom:bad", result.cause?.message)
        assertNull(container.get("bad"))
        assertTrue(stagingDir.listFiles()!!.isEmpty())
        // 未到达 ENABLE，直接关闭而不走 DISABLE
        assertFalse("DISABLE:bad" in platform.events)
    }

    @Test
    fun `plugin aborting during startup is disabled and reported`() {
        platform.abortOnEnable += "quitter"
        pluginJar(dir, "quitter")

        val result = container.load(File("quitter"))

        assertFalse(result.success)
        assertTrue(result.message.contains("aborted during startup"), result.message)
        assertTrue("DISABLE:quitter" in platform.events, platform.events.toString())
        assertNull(container.get("quitter"))
        assertTrue(stagingDir.listFiles()!!.isEmpty())
    }

    @Test
    fun `reloadAll unloads everything and rescans the directory`() {
        pluginJar(dir, "base")
        assertAllSuccess(container.loadAll())
        val oldBase = container.get("base")!!
        pluginJar(dir, "extra")

        val results = container.reloadAll()

        assertAllSuccess(results)
        assertEquals(listOf("base", "extra"), results.map { it.id })
        assertNotSame(oldBase, container.get("base"))
    }

    @Test
    fun `rebindHost remounts all plugins under the new host`() {
        pluginJar(dir, "base")
        pluginJar(dir, "child", depend = listOf("base"))
        assertAllSuccess(container.loadAll())
        val newHost = host()
        platform.events.clear()

        assertAllSuccess(container.rebindHost(newHost))

        assertSame(newHost, container.hostContext)
        assertSame(newHost, container.get("child")!!.context.parent)
        assertEquals(listOf("DISABLE:child", "DISABLE:base", "ENABLE:base", "ENABLE:child"), platform.toggles())
        assertTrue(container.rebindHost(newHost).isEmpty())
    }

    @Test
    fun `close unloads in reverse order and deactivates the container`() {
        pluginJar(dir, "base")
        pluginJar(dir, "child", depend = listOf("base"))
        assertAllSuccess(container.loadAll())
        assertSame(container, LightPluginContainer.find(host.pluginId))
        assertTrue(container in LightPluginContainer.activeContainers())
        platform.events.clear()

        container.close()

        assertTrue(container.isClosed)
        assertEquals(listOf("DISABLE:child", "DISABLE:base"), platform.toggles())
        assertNull(LightPluginContainer.find(host.pluginId))
        assertFalse(container in LightPluginContainer.activeContainers())
        assertTrue(stagingDir.listFiles().isNullOrEmpty())
        val closed = container.load(File("base"))
        assertFalse(closed.success)
        assertTrue(closed.message.contains("is closed"), closed.message)
        assertTrue(container.loadAll().isEmpty())
    }

    @Test
    fun `closing the host closes its private container`() {
        pluginJar(dir, "base")
        assertAllSuccess(container.loadAll())

        host.close()

        assertTrue(container.isClosed)
        assertEquals(listOf("ENABLE:base", "DISABLE:base"), platform.toggles())
    }

    @Test
    fun `stale staged copies are cleaned up on construction`() {
        val stale = writeJar(File(stagingDir, "leftover-42.jar"))

        LightPluginContainer(host(), dir).close()

        assertFalse(stale.exists())
    }

    @Test
    fun `native dataRoot shares the host plugins directory and falls back to plugins`() {
        val pluginsDir = File(tempDir, "plugins")
        val hostInPlugins = newHost(platform, File(pluginsDir, "HostPlugin")).also { hosts += it }
        val hostAtRoot = newHost(platform, File(".")).also { hosts += it }
        val hostWithoutData = PluginContext(Any(), "NoDataHost", FakePlatform::class.java.classLoader).also { hosts += it }

        assertEquals(pluginsDir, LightPluginRuntime.dataRoot(hostInPlugins))
        assertEquals(File("plugins"), LightPluginRuntime.dataRoot(hostAtRoot))
        assertEquals(File("plugins"), LightPluginRuntime.dataRoot(hostWithoutData))
    }
}

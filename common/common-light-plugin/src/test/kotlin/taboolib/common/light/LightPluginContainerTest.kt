package taboolib.common.light

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.boot.ClassLoaderBridge
import taboolib.boot.Environment
import taboolib.common.LifeCycle
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.platform.PlatformProvider
import java.io.File
import java.lang.ref.WeakReference
import java.net.URL
import java.net.URLClassLoader
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider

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
        assertEquals(listOf("ACTIVE:child", "RELOAD:base", "RELOAD:child"), platform.events.takeLast(3))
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
    fun `reload cycles release the previous context and loader binding`() {
        pluginJar(dir, "cycles")
        assertTrue(container.load(File("cycles")).success)
        repeat(100) {
            val old = container.get("cycles")!!
            val result = container.reload(old.id)
            assertTrue(result.success, result.message)
            assertNotSame(old.classLoader, result.plugin!!.classLoader)
            assertNull(old.context.pluginClassLoader)
            assertEquals(0, old.context.closeableCount)
            assertEquals("CLOSED", old.context.closeReport.state)
        }
        assertTrue(container.unload("cycles").success)
        assertNull(container.get("cycles"))
    }

    @Test
    fun `failed cleanup blocks reload and manual remount`() {
        pluginJar(dir, "bad-close")
        val plugin = container.load(File("bad-close")).plugin!!
        plugin.context.registerCloseable { error("injected") }
        val result = container.reload(plugin.id)
        assertFalse(result.success, result.message)
        assertEquals(1, plugin.context.closeReport.failed)
        assertNull(container.get(plugin.id))
        assertFalse(container.load(File(plugin.id)).success)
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
        assertEquals(listOf("RELOAD:base"), platform.events.filter { it.startsWith("RELOAD:") })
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

    @Test
    fun `class resource checks follow the dependency diamond without defining classes or sharing resources`() {
        val api = writeJar(File(tempDir, "api.jar"), mapOf("example/Event.class" to "invalid bytecode", "private.yml" to "private"))
        val empty = writeJar(File(tempDir, "empty.jar"))
        val native = compileIsolatedClass("example.external", "NativeEvent")
        val parent = URLClassLoader(emptyArray(), javaClass.classLoader)
        val root = LightPluginClassLoader("api", api, parent, nativeDependencyLoaders = listOf(native))
        val left = LightPluginClassLoader("left", empty, parent, listOf(root))
        val right = LightPluginClassLoader("right", empty, parent, listOf(root))
        val consumer = LightPluginClassLoader("consumer", empty, parent, listOf(left, right))
        try {
            assertTrue(consumer.canResolveClassResource("example/Event.class"))
            assertNull(consumer.getResource("example/Event.class"))
            assertFalse(consumer.canResolveClassResource("private.yml"))
            assertNull(consumer.getResource("private.yml"))
            assertThrows(ClassFormatError::class.java) { consumer.loadClass("example.Event") }
            assertFalse(consumer.canResolveClassResource("example/Missing.class"))
            assertTrue(root.canResolveClassResource("example/external/NativeEvent.class"))
            assertFalse(consumer.canResolveClassResource("example/external/NativeEvent.class"))
        } finally {
            listOf(consumer, right, left, root, parent, native).forEach { it.close() }
        }
    }

    @Test
    fun `native plugin dependencies delegate classloading only to declared dependents`() {
        val vaultLoader = compileIsolatedClass("com.external.vault", "VaultApi")
        try {
            platform.nativePlugins += "Vault"
            platform.nativePluginClassLoaders["Vault"] = vaultLoader
            pluginJar(dir, "with-vault", depend = listOf("Vault"))
            pluginJar(dir, "without-vault")

            assertAllSuccess(container.loadAll())
            val withVault = container.get("with-vault")!!
            val withoutVault = container.get("without-vault")!!

            val loadedClass = withVault.classLoader.loadClass("com.external.vault.VaultApi")
            assertSame(vaultLoader, loadedClass.classLoader)
            assertThrows(ClassNotFoundException::class.java) {
                withoutVault.classLoader.loadClass("com.external.vault.VaultApi")
            }
        } finally {
            vaultLoader.close()
        }
    }

    @Test
    fun `kernel-managed container binds declared active TabooLib native depend as parent and cascades unload`() {
        val adyLoader = compileIsolatedClass("com.host.ady", "AdyApi")
        val frontierLoader = compileIsolatedClass("com.host.frontier", "FrontierApi")
        val adyCtx = PluginContext("Adyeshach", "2.1.35", File(tempDir, "Adyeshach"), null, adyLoader, Any()).apply {
            put(PlatformProvider.CONTEXT_KEY, platform)
            currentLifeCycle = LifeCycle.ACTIVE
        }.also { hosts += it }
        val frontierCtx = PluginContext("Frontier", "1.0.0", File(tempDir, "Frontier"), null, frontierLoader, Any()).apply {
            put(PlatformProvider.CONTEXT_KEY, platform)
            currentLifeCycle = LifeCycle.ACTIVE
        }.also { hosts += it }
        val nativeDir = File(tempDir, "native-light").apply { mkdirs() }
        val nativeContainer = LightPluginContainer(
            initialHostContext = adyCtx,
            directory = nativeDir,
            dataRoot = File(tempDir, "plugins"),
            stagingDir = File(nativeDir, ".runtime"),
            containerId = "TestNative",
            isKernelManaged = true,
            createDirIfMissing = true,
        )
        try {
            KernelHooks.onPluginAttach(adyCtx)
            KernelHooks.onPluginAttach(frontierCtx)
            platform.nativePlugins += listOf("Adyeshach", "Frontier")
            platform.nativePluginClassLoaders["Adyeshach"] = adyLoader
            platform.nativePluginClassLoaders["Frontier"] = frontierLoader

            pluginJar(nativeDir, "auction", depend = listOf("Frontier"))
            pluginJar(nativeDir, "auction-ext", depend = listOf("auction"))
            pluginJar(nativeDir, "standalone")

            assertAllSuccess(nativeContainer.loadAll())
            val auction = nativeContainer.get("auction")!!
            val standalone = nativeContainer.get("standalone")!!
            // 原生容器应直接以声明依赖的活跃 TabooLib 原生插件 Frontier 作为父加载器，而非首宿主 Adyeshach
            assertSame(frontierLoader, auction.classLoader.parent)
            assertSame(adyLoader, standalone.classLoader.parent)
            assertSame(frontierLoader, auction.classLoader.loadClass("com.host.frontier.FrontierApi").classLoader)

            platform.events.clear()
            val unloaded = nativeContainer.unloadNativeDependents("Frontier")
            assertAllSuccess(unloaded)
            assertEquals(listOf("DISABLE:auction-ext", "DISABLE:auction"), platform.toggles())
            assertNull(nativeContainer.get("auction"))
            assertNull(nativeContainer.get("auction-ext"))
            assertSame(standalone, nativeContainer.get("standalone"))
        } finally {
            nativeContainer.close()
            KernelHooks.onPluginDetach(frontierCtx)
            KernelHooks.onPluginDetach(adyCtx)
            frontierLoader.close()
            adyLoader.close()
        }
    }

    @Test
    fun `native light plugin dataRoot supports optional env and system property overrides`() {
        val prevDir = System.getProperty("taboolib.light-plugins")
        val prevData = System.getProperty("taboolib.light-plugins-data")
        val pluginsDir = File(tempDir, "plugins").apply { mkdirs() }
        val hostData = File(pluginsDir, "HostPlugin").apply { mkdirs() }
        val nativeDir = File(tempDir, "custom-light-plugins").apply { mkdirs() }
        val customDataRoot = File(tempDir, "shared-data")
        val nativeHost = PluginContext("HostPlugin", "1.0.0", hostData, null, javaClass.classLoader, Any()).apply {
            put(PlatformProvider.CONTEXT_KEY, platform)
            currentLifeCycle = LifeCycle.ACTIVE
        }.also { hosts += it }

        try {
            System.setProperty("taboolib.light-plugins", nativeDir.absolutePath)
            System.clearProperty("taboolib.light-plugins-data")

            // Environment 优先级：系统属性 > env.properties > null，忽略纯空白
            val env = Properties().apply { setProperty("file-light-plugins-data", "  self  ") }
            assertEquals("self", Environment.fileLightPluginsData(env))
            assertNull(Environment.fileLightPluginsData(Properties().apply { setProperty("file-light-plugins-data", "   ") }))
            System.setProperty("taboolib.light-plugins-data", "  ${customDataRoot.absolutePath}  ")
            assertEquals(customDataRoot.absolutePath, Environment.fileLightPluginsData(env))

            // LightPluginRuntime.dataRoot 解析：默认 plugins/、self -> directory()、plugins -> plugins/、自定义路径
            System.clearProperty("taboolib.light-plugins-data")
            assertEquals(pluginsDir, LightPluginRuntime.dataRoot(nativeHost))

            System.setProperty("taboolib.light-plugins-data", "self")
            assertEquals(nativeDir, LightPluginRuntime.dataRoot(nativeHost))

            System.setProperty("taboolib.light-plugins-data", "plugins")
            assertEquals(pluginsDir, LightPluginRuntime.dataRoot(nativeHost))

            System.setProperty("taboolib.light-plugins-data", customDataRoot.absolutePath)
            assertEquals(customDataRoot, LightPluginRuntime.dataRoot(nativeHost))

            // 端到端验证：开启 self 后原生容器将数据目录直接落在 light-plugins/<id>/
            System.setProperty("taboolib.light-plugins-data", "self")
            pluginJar(nativeDir, "demo")
            LightPluginRuntime.startNative(nativeHost)
            val runtimeContainer = LightPluginRuntime.container()
            assertEquals(nativeDir, runtimeContainer?.dataRoot)
            assertEquals(File(nativeDir, "demo"), runtimeContainer?.get("demo")?.dataFolder)
        } finally {
            LightPluginRuntime.stopNative()
            if (prevDir == null) System.clearProperty("taboolib.light-plugins") else System.setProperty("taboolib.light-plugins", prevDir)
            if (prevData == null) System.clearProperty("taboolib.light-plugins-data") else System.setProperty("taboolib.light-plugins-data", prevData)
        }
    }

    @Test
    fun `local class resolution bypasses parent CNFE storm while preserving parent-first contract and DAG isolation`() {
        val grandParentJar = compileJarFile("grandparent.jar", mapOf(
            "com.server.api.ServerApi" to "package com.server.api; public final class ServerApi { public static String origin() { return \"grandParent\"; } }",
        ))
        val libraryJar = compileJarFile("library.jar", mapOf(
            "com.taboo.shared.SharedRuntime" to "package com.taboo.shared; public final class SharedRuntime { public static String origin() { return \"libraryLoader\"; } }",
        ))
        val hostJar = compileJarFile("host.jar", mapOf(
            "com.host.api.HostApi" to "package com.host.api; public final class HostApi { public static String origin() { return \"host\"; } }",
        ))
        // 故意打入与 grandParent / libraryLoader / host 同名的类，严格验证 parent-first 零退化
        val rootJar = compileJarFile("root.jar", mapOf(
            "com.light.root.RootService" to """
                package com.light.root;
                public final class RootService {
                    public static final class Payload { public final String tag; public Payload(String tag) { this.tag = tag; } }
                    public static String greet(String who) { return new Payload("root:" + who).tag; }
                }
            """.trimIndent(),
            "com.host.api.HostApi" to "package com.host.api; public final class HostApi { public static String origin() { return \"light-shaded\"; } }",
            "com.server.api.ServerApi" to "package com.server.api; public final class ServerApi { public static String origin() { return \"light-shaded\"; } }",
            "com.taboo.shared.SharedRuntime" to "package com.taboo.shared; public final class SharedRuntime { public static String origin() { return \"light-shaded\"; } }",
        ))
        val leftJar = compileJarFile("left.jar", mapOf(
            "com.light.left.LeftService" to "package com.light.left; import com.light.root.RootService; public final class LeftService { public static String call() { return \"L->\" + RootService.greet(\"left\"); } }",
        ), classpath = listOf(rootJar))
        val rightJar = compileJarFile("right.jar", mapOf(
            "com.light.right.RightService" to "package com.light.right; import com.light.root.RootService; public final class RightService { public static String call() { return \"R->\" + RootService.greet(\"right\"); } }",
        ), classpath = listOf(rootJar))
        val consumerJar = compileJarFile("consumer.jar", mapOf(
            "com.light.consumer.ConsumerApp" to """
                package com.light.consumer;
                import com.host.api.HostApi;
                import com.server.api.ServerApi;
                import com.taboo.shared.SharedRuntime;
                import com.light.left.LeftService;
                import com.light.right.RightService;
                public final class ConsumerApp {
                    public static String summary() {
                        return HostApi.origin() + "|" + ServerApi.origin() + "|" + SharedRuntime.origin() + "|" + LeftService.call() + "|" + RightService.call();
                    }
                }
            """.trimIndent(),
        ), classpath = listOf(rootJar, leftJar, rightJar, hostJar, grandParentJar, libraryJar))
        val siblingJar = compileJarFile("sibling.jar", mapOf(
            "com.light.sibling.SiblingOnly" to "package com.light.sibling; public final class SiblingOnly {}",
        ))

        val grandParent = URLClassLoader(arrayOf(grandParentJar.toURI().toURL()), javaClass.classLoader)
        val libraryLoader = URLClassLoader(arrayOf(libraryJar.toURI().toURL()), null)
        val countingParent = CountingPaperLikeParentClassLoader(arrayOf(hostJar.toURI().toURL()), grandParent, libraryLoader)
        val root = LightPluginClassLoader("root", rootJar, countingParent)
        val left = LightPluginClassLoader("left", leftJar, countingParent, listOf(root))
        val right = LightPluginClassLoader("right", rightJar, countingParent, listOf(root))
        val consumer = LightPluginClassLoader("consumer", consumerJar, countingParent, listOf(left, right))
        val sibling = LightPluginClassLoader("sibling", siblingJar, countingParent)

        try {
            val appClass = consumer.loadClass("com.light.consumer.ConsumerApp")
            assertSame(consumer, appClass.classLoader)
            assertEquals("host|grandParent|libraryLoader|L->root:left|R->root:right", appClass.getMethod("summary").invoke(null))

            // ① 自有与依赖 DAG 命中且父链无该类时，0 次向 parent.loadClass 抛 ClassNotFoundException、0 次触发跨插件 Group 查找
            assertEquals(0, countingParent.cnfeThrown.get())
            assertEquals(0, countingParent.groupLookups.get())

            // ② parent / grandParent / libraryLoader 与 stagedJar 同时拥有同名类时，100% 返回父链中的 Class
            for (loader in listOf(root, consumer)) {
                assertSame(countingParent, loader.loadClass("com.host.api.HostApi").classLoader)
                assertSame(grandParent, loader.loadClass("com.server.api.ServerApi").classLoader)
                assertSame(libraryLoader, loader.loadClass("com.taboo.shared.SharedRuntime").classLoader)
            }
            assertEquals(0, countingParent.cnfeThrown.get())

            // ③ 菱形依赖 DAG 类唯一性 & 未声明依赖兄弟物理隔离
            val rootClass = consumer.loadClass("com.light.root.RootService")
            assertSame(root, rootClass.classLoader)
            assertSame(left.loadClass("com.light.root.RootService"), rootClass)
            assertSame(right.loadClass("com.light.root.RootService"), rootClass)
            assertThrows(ClassNotFoundException::class.java) { consumer.loadClass("com.light.sibling.SiblingOnly") }
            assertThrows(ClassNotFoundException::class.java) { sibling.loadClass("com.light.root.RootService") }
            assertEquals(2, countingParent.cnfeThrown.get())
        } finally {
            listOf(sibling, consumer, right, left, root, countingParent, libraryLoader, grandParent).forEach { it.close() }
        }
    }

    @Test
    fun `hot reload and dynamic addURL load new classes with zero parent CNFE and release old loader`() {
        val countingParent = CountingPaperLikeParentClassLoader(emptyArray(), javaClass.classLoader, null)
        val customHost = PluginContext("CountingHost", "1.0.0", tempDir, null, countingParent, Any()).apply {
            put(PlatformProvider.CONTEXT_KEY, platform)
            currentLifeCycle = LifeCycle.ACTIVE
        }.also { hosts += it }
        val coreClasspath = listOf(File(PluginContext::class.java.protectionDomain.codeSource.location.toURI()))
        val holderSrc = "package com.light.hot.boot; import taboolib.common.runtime.PluginContext; public final class PluginContextHolder { public static void bind(PluginContext c) {} public static void unbind(PluginContext c) {} }"
        val reloadDir = File(tempDir, "reload-light")

        LightPluginContainer(customHost, reloadDir).use { reloadContainer ->
            compileJarFile(
                File(reloadDir, "hot-mod.jar"),
                mapOf(
                    "com.light.hot.HotService" to "package com.light.hot; public final class HotService { public static String version() { return \"v1\"; } }",
                    "com.light.hot.boot.PluginContextHolder" to holderSrc,
                ),
                classpath = coreClasspath,
                extraEntries = mapOf(FakePlatform.DESCRIPTOR_ENTRY to "name=hot-mod\nversion=1.0.0\nmain=com.light.hot.HotService\n"),
            )
            assertTrue(reloadContainer.load(File("hot-mod")).success)
            val v1Ref = loadHotVersionAndCaptureWeakLoader(reloadContainer, "v1")
            assertEquals(0, countingParent.cnfeThrown.get())

            compileJarFile(
                File(reloadDir, "hot-mod.jar"),
                mapOf(
                    "com.light.hot.HotService" to "package com.light.hot; public final class HotService { public static String version() { return \"v2:\" + HotExtra.tag(); } }",
                    "com.light.hot.HotExtra" to "package com.light.hot; public final class HotExtra { public static String tag() { return \"extra\"; } }",
                    "com.light.hot.boot.PluginContextHolder" to holderSrc,
                ),
                classpath = coreClasspath,
                extraEntries = mapOf(FakePlatform.DESCRIPTOR_ENTRY to "name=hot-mod\nversion=2.0.0\nmain=com.light.hot.HotService\n"),
            )
            assertTrue(reloadContainer.reload("hot-mod").success)
            val v2Loader = reloadContainer.get("hot-mod")!!.classLoader
            assertEquals("v2:extra", v2Loader.loadClass("com.light.hot.HotService").getMethod("version").invoke(null))
            assertEquals(0, countingParent.cnfeThrown.get())

            repeat(5) {
                System.gc()
                Thread.sleep(15)
                if (v1Ref.get() == null) return@repeat
            }
            assertNull(v1Ref.get())
        }

        // 动态 addURL（如 @NMSProxy 临时转译 JAR）同样零父异常加载
        val baseJar = writeJar(File(tempDir, "empty-base.jar"))
        val dynamicJar = compileJarFile("dynamic-proxy.jar", mapOf(
            "com.light.dyn.TranslatedProxy" to "package com.light.dyn; public final class TranslatedProxy { public static String ping() { return \"pong\"; } }",
        ))
        LightPluginClassLoader("dyn", baseJar, countingParent).use { cl ->
            ClassLoaderBridge.addUrl(cl, dynamicJar.toURI().toURL())
            assertTrue(cl.canResolveClassResource("com/light/dyn/TranslatedProxy.class"))
            val proxyCls = cl.loadClass("com.light.dyn.TranslatedProxy")
            assertSame(cl, proxyCls.classLoader)
            assertEquals("pong", proxyCls.getMethod("ping").invoke(null))
            assertEquals(0, countingParent.cnfeThrown.get())
        }
        countingParent.close()
    }

    @Test
    fun `loadAll parallel preparation mounts DAG reuses ownClasses and index-reflex cache and leaks zero staged jars`() {
        val countingParent = CountingPaperLikeParentClassLoader(emptyArray(), javaClass.classLoader, null)
        val parallelDir = File(tempDir, "parallel-light")
        val customHost = PluginContext("ParallelHost", "1.0.0", tempDir, null, countingParent, Any()).apply {
            put(PlatformProvider.CONTEXT_KEY, platform)
            currentLifeCycle = LifeCycle.ACTIVE
        }.also { hosts += it }
        val coreCp = listOf(File(PluginContext::class.java.protectionDomain.codeSource.location.toURI()))

        fun buildJar(id: String, cls: String, code: String, depend: List<String> = emptyList(), cp: List<File> = emptyList()): File {
            val pkg = cls.substringBeforeLast('.')
            val holder = "$pkg.boot.PluginContextHolder" to
                "package $pkg.boot; import taboolib.common.runtime.PluginContext; public final class PluginContextHolder { public static void bind(PluginContext c) {} public static void unbind(PluginContext c) {} }"
            val desc = "name=$id\nversion=1.0.0\nmain=$cls\ndepend=${depend.joinToString(",")}"
            return compileJarFile(
                File(parallelDir, "$id.jar"),
                mapOf(cls to code, holder),
                classpath = coreCp + cp,
                extraEntries = mapOf(FakePlatform.DESCRIPTOR_ENTRY to desc),
            ).also { org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(it, taboolib.common.io.TABOOLIB_INDEX_ENTRY) }
        }

        val p1Jar = buildJar("p1", "com.light.p1.P1Api", "package com.light.p1; @Deprecated public final class P1Api { public static String tag() { return \"p1\"; } }")
        buildJar("p2", "com.light.p2.P2Service", "package com.light.p2; import com.light.p1.P1Api; @Deprecated public final class P2Service { public static String call() { return P1Api.tag() + \"->p2\"; } }", listOf("p1"), listOf(p1Jar))
        val p3Jar = buildJar("p3-fail", "com.light.p3.P3Bad", "package com.light.p3; @Deprecated public final class P3Bad {}")
        buildJar("p4-down", "com.light.p4.P4Skip", "package com.light.p4; import com.light.p3.P3Bad; public final class P4Skip { P3Bad r; }", listOf("p3-fail"), listOf(p3Jar))
        buildJar("p5-miss", "com.light.p5.P5Miss", "package com.light.p5; public final class P5Miss {}", listOf("absent-dep"))
        val p6Jar = buildJar("p6-ok", "com.light.p6.P6Ok", "package com.light.p6; @Deprecated public final class P6Ok { public static String ok() { return \"p6\"; } }")
        File(parallelDir, "p7-corrupt.jar").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(0x13, 0x37)) }

        val seededCaches = listOf(Triple("p1", p1Jar, "com.light.p1.P1Api"), Triple("p6-ok", p6Jar, "com.light.p6.P6Ok")).map { (id, jar, cls) ->
            URLClassLoader(arrayOf(jar.toURI().toURL()), countingParent).use { cl ->
                PluginContext(id, "1.0.0", tempDir, jar, cl, Any()).use { ctx ->
                    taboolib.common.BinaryCache.bindSourcePath(ctx, jar.canonicalPath)
                    java.util.jar.JarFile(jar).use { jf -> assertNotEquals(null, taboolib.common.io.PluginClassIndex.resolve(cls, ctx) { jf }) }
                    taboolib.common.io.PluginClassIndex.flushReflexCache(ctx)
                    taboolib.common.io.PluginClassIndex.reflexCacheName(ctx)
                }
            }
        }

        platform.failOnEnable += "p3-fail"
        try {
            assertNotEquals(null, taboolib.common.io.PluginClassIndex.readReflexCacheBytes("p1", p1Jar.canonicalPath, p1Jar))
            // 挂载前删除磁盘缓存，确保下面命中只能来自并行预备阶段预读注入的 reflexCacheBytes（绝非主线程回退读盘）
            LightPluginContainer(customHost, parallelDir).use { c ->
                val results = c.loadAll()
                seededCaches.forEach(taboolib.common.BinaryCache::drop)
                assertEquals(3, results.count { it.success })
                assertEquals(listOf("p1", "p6-ok", "p2"), c.list().map { it.id })
                val (p1, p2, p6) = Triple(c.get("p1")!!, c.get("p2")!!, c.get("p6-ok")!!)
                assertEquals("p1->p2", p2.classLoader.loadClass("com.light.p2.P2Service").getMethod("call").invoke(null))
                assertEquals(0, countingParent.cnfeThrown.get())
                assertEquals("com.light.p1.P1Api", taboolib.common.io.PluginClassIndex.resolve("com.light.p1.P1Api", p1.context) { org.junit.jupiter.api.Assertions.fail("Must hit pre-seeded cache") }?.name)
                assertEquals(setOf(p1.stagedJar, p2.stagedJar, p6.stagedJar), c.stagingDir.listFiles()?.toSet().orEmpty())
            }
            assertTrue(File(parallelDir, ".runtime").listFiles().isNullOrEmpty())
        } finally {
            platform.failOnEnable.remove("p3-fail")
            seededCaches.forEach(taboolib.common.BinaryCache::drop)
            countingParent.close()
        }
    }

    @Test
    fun `scanOwnClasses indexes multi-release entries and pre-supplied set skips JarFile reopen`() {
        val mrJar = File(tempDir, "mr.jar")
        val major = taboolib.common.BinaryCache.currentJvmMajorVersion()
        JarOutputStream(mrJar.outputStream()).use { jos ->
            listOf("com/mr/Base.class", "META-INF/versions/$major/com/mr/Active.class", "META-INF/versions/${major + 10}/com/mr/Future.class", "module-info.class").forEach {
                jos.putNextEntry(JarEntry(it)); jos.write(0); jos.closeEntry()
            }
        }
        assertEquals(setOf("com/mr/Base.class", "META-INF/versions/$major/com/mr/Active.class".substringAfter("$major/")), LightPluginClassLoader.scanOwnClasses(mrJar))
        URLClassLoader(emptyArray(), javaClass.classLoader).use { parent ->
            LightPluginClassLoader("pre", writeJar(File(tempDir, "empty.jar")), parent, ownClasses = setOf("com/pre/Only.class")).use { cl ->
                assertTrue(cl.canResolveClassResource("com/pre/Only.class"))
                assertFalse(cl.canResolveClassResource("com/pre/Other.class"))
            }
        }
    }

    private fun loadHotVersionAndCaptureWeakLoader(targetContainer: LightPluginContainer, expected: String): WeakReference<LightPluginClassLoader> {
        val loader = targetContainer.get("hot-mod")!!.classLoader
        assertEquals(expected, loader.loadClass("com.light.hot.HotService").getMethod("version").invoke(null))
        return WeakReference(loader)
    }

    /** 模拟 Paper `PluginClassLoader`：`getResource` 仅检索自身与 [libraryLoader]，`loadClass` 未命中时计入跨插件 Group 与 CNFE。 */
    private class CountingPaperLikeParentClassLoader(
        urls: Array<URL>,
        parent: ClassLoader?,
        private val libraryLoader: ClassLoader?,
    ) : URLClassLoader(urls, parent) {

        val cnfeThrown = AtomicInteger(0)
        val groupLookups = AtomicInteger(0)

        override fun getResource(name: String): URL? = findResource(name) ?: libraryLoader?.getResource(name)

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            try {
                return super.loadClass(name, resolve)
            } catch (_: ClassNotFoundException) {
            }
            if (libraryLoader != null) {
                try {
                    return libraryLoader.loadClass(name).also { if (resolve) resolveClass(it) }
                } catch (_: ClassNotFoundException) {
                }
            }
            groupLookups.incrementAndGet()
            cnfeThrown.incrementAndGet()
            throw ClassNotFoundException(name)
        }
    }

    private fun compileJarFile(
        fileName: String,
        sources: Map<String, String>,
        classpath: List<File> = emptyList(),
        extraEntries: Map<String, String> = emptyMap(),
    ): File = compileJarFile(File(tempDir, fileName), sources, classpath, extraEntries)

    private fun compileJarFile(
        outJar: File,
        sources: Map<String, String>,
        classpath: List<File> = emptyList(),
        extraEntries: Map<String, String> = emptyMap(),
    ): File {
        val work = File(tempDir, "compile-${outJar.nameWithoutExtension}-${System.nanoTime()}").apply { mkdirs() }
        val srcDir = File(work, "src").apply { mkdirs() }
        val outDir = File(work, "out").apply { mkdirs() }
        val javaFiles = sources.map { (fqcn, code) ->
            File(srcDir, "${fqcn.replace('.', '/')}.java").apply {
                parentFile.mkdirs()
                writeText(code)
            }
        }
        val compiler = ToolProvider.getSystemJavaCompiler() ?: error("JDK compiler unavailable")
        val args = mutableListOf("-d", outDir.absolutePath)
        if (classpath.isNotEmpty()) {
            args += listOf("-cp", classpath.joinToString(File.pathSeparator) { it.absolutePath })
        }
        args += javaFiles.map { it.absolutePath }
        assertEquals(0, compiler.run(null, null, null, *args.toTypedArray()), "Failed to compile ${outJar.name}")

        outJar.parentFile.mkdirs()
        JarOutputStream(outJar.outputStream()).use { jar ->
            val rootPath = outDir.toPath()
            outDir.walkTopDown().filter { it.isFile }.forEach { clsFile ->
                jar.putNextEntry(JarEntry(rootPath.relativize(clsFile.toPath()).toString().replace(File.separatorChar, '/')))
                jar.write(clsFile.readBytes())
                jar.closeEntry()
            }
            for ((entryName, text) in extraEntries) {
                jar.putNextEntry(JarEntry(entryName))
                jar.write(text.toByteArray(Charsets.UTF_8))
                jar.closeEntry()
            }
        }
        return outJar
    }

    private fun compileIsolatedClass(pkg: String, simpleName: String): URLClassLoader {
        val work = File(tempDir, "isolated-$simpleName-${System.nanoTime()}").apply { mkdirs() }
        val src = File(work, "${pkg.replace('.', '/')}/$simpleName.java").apply { parentFile.mkdirs() }
        src.writeText("package $pkg; public class $simpleName {}\n")
        val compiler = ToolProvider.getSystemJavaCompiler() ?: error("JDK compiler unavailable")
        val code = compiler.run(null, null, null, "-d", work.absolutePath, src.absolutePath)
        assertEquals(0, code, "Failed to compile $pkg.$simpleName")
        return URLClassLoader(arrayOf(work.toURI().toURL()), null)
    }
}

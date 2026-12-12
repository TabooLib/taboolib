package taboolib.platform

import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import taboolib.common.LifeCycle
import taboolib.common.dev.DevCommandDispatcher
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.light.LightPluginContainer
import taboolib.common.light.LightPluginRuntime
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common5.FileWatcher
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.net.URL
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Logger
import javax.tools.ToolProvider

/**
 * `common-light-plugin` + `common-dev` 全维度自动化验收：
 * 1. 宿主共享 API 类型同源 + 兄弟轻插件类隔离 + child-first 私有资源 + 独立数据目录 + 不扰动 KernelHooks / bStats；
 * 2. Windows 零锁文件原地覆盖源 JAR + 毫秒级热重载 + 旧 LightPluginClassLoader 100% GC 回收；
 * 3. `depends` 拓扑排序 + 环依赖拒绝 + `Plugin.onEnable()` 异常原子回滚 + 级联重载 + 宿主关闭自动逆序卸载；
 * 4. 100 个轻插件单宿主压测 + 批量热重载 + 100/100 ClassLoader 零泄漏门禁；
 * 5. 三层真实跨模块代码依赖（economy -> shop -> vip-shop）+ 无关兄弟隔离 + 原地覆盖 v1->v2 级联热重载 0 泄漏；
 * 6. 首加载 TabooLib 插件经 KernelHooks SPI 自动原生激活 `light-plugins/` + 宿主交接 0 泄漏 + `/taboo light` 跨平台指令调度；
 * 7. `FileWatcher.INSTANCE` 多插件热卸载存活验证。
 */
class LightPluginTest {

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
            SharedBukkitPlatformTest.setupMockBukkitServer()
        }

        @JvmStatic
        val events = CopyOnWriteArrayList<String>()
    }

    @Test
    fun testLightPluginIsolationSharedHostApiChildFirstResourcesAndZeroKernelPollution() {
        events.clear()
        val hostJar = compileJar(
            tempDir.resolve("host-src").toFile(),
            tempDir.resolve("ServerCore.jar").toFile(),
            mapOf(
                "com/test/host/HostBus.java" to """
                    package com.test.host;
                    public final class HostBus {
                        public static String ping(String from) { return "host-ack:" + from; }
                    }
                """.trimIndent()
            ),
            mapOf("config.yml" to "owner: host\n")
        )
        val hostData = tempDir.resolve("host-data").toFile().apply { mkdirs() }
        val hostCl = ChildFirstCL(arrayOf(hostJar.toURI().toURL()), javaClass.classLoader)
        val hostPlugin = createMockPlugin("ServerCore", hostData)
        val hostSession = BukkitRuntime.createAndAttach(hostPlugin, "ServerCore", "1.0.0", hostData, hostJar, hostCl, "com.test.host")
        try {
            hostSession.lifeCycle(LifeCycle.CONST); hostSession.lifeCycle(LifeCycle.INIT); hostSession.lifeCycle(LifeCycle.LOAD); hostSession.lifeCycle(LifeCycle.ENABLE); hostSession.lifeCycle(LifeCycle.ACTIVE)

            val dir = File(hostData, "light-plugins").apply { mkdirs() }
            val shopJar = compileJar(
                tempDir.resolve("shop-src").toFile(),
                File(dir, "shop.jar"),
                mapOf(
                    "com/test/light/shop/ShopFeature.java" to """
                        package com.test.light.shop;
                        import taboolib.common.LifeCycle;
                        import taboolib.common.TabooLib;
                        import taboolib.common.platform.Awake;
                        import taboolib.common.platform.function.IOKt;
                        import taboolib.platform.LightPluginTest;
                        import com.test.host.HostBus;
                        import java.io.File;
                        import java.nio.charset.StandardCharsets;
                        import java.nio.file.Files;
                        public final class ShopFeature extends taboolib.common.platform.Plugin {
                            @Override public void onReload() {
                                LightPluginTest.getEvents().add("MAIN_RELOAD:" + TabooLib.activeContext().getPluginId());
                            }
                            @Awake(LifeCycle.RELOAD) public static void afterReload() {
                                LightPluginTest.getEvents().add("AWAKE_RELOAD:" + TabooLib.activeContext().getPluginId());
                            }
                            @Awake(LifeCycle.ENABLE)
                            public static void enableFeature() throws Exception {
                                String id = TabooLib.activeContext().getPluginId();
                                boolean child = TabooLib.activeContext().isChild();
                                String ack = HostBus.ping(id);
                                File cfg = IOKt.releaseResourceFile("config.yml", true, "config.yml", TabooLib.activeContext());
                                String cfgText = new String(Files.readAllBytes(cfg.toPath()), StandardCharsets.UTF_8).trim();
                                LightPluginTest.getEvents().add("ENABLE:" + id + ":child=" + child + ":" + ack + ":" + cfgText);
                            }
                            @Awake(LifeCycle.ACTIVE)
                            public static void activeFeature() {
                                LightPluginTest.getEvents().add("ACTIVE:" + TabooLib.activeContext().getPluginId());
                            }
                            @Awake(LifeCycle.DISABLE)
                            public static void disableFeature() {
                                LightPluginTest.getEvents().add("DISABLE:" + TabooLib.activeContext().getPluginId());
                            }
                        }
                    """.trimIndent()
                ),
                mapOf(
                    "plugin.yml" to "name: shop\nversion: 2.1.0\nmain: com.test.light.shop.boot.BukkitPlugin\n",
                    "META-INF/taboolib/manifest.properties" to "runtime-mode=shared\nseries=6.5\nversion=6.5.0\nplugin-id=shop\nplugin-package=com.test.light.shop\n",
                    "config.yml" to "owner: shop\n"
                ),
                extraClasspath = listOf(hostJar)
            )
            val questJar = compileJar(
                tempDir.resolve("quest-src").toFile(),
                File(dir, "quest.jar"),
                mapOf(
                    "com/test/light/quest/QuestFeature.java" to """
                        package com.test.light.quest;
                        import taboolib.common.LifeCycle;
                        import taboolib.common.TabooLib;
                        import taboolib.common.platform.Awake;
                        import taboolib.common.platform.function.IOKt;
                        import taboolib.platform.LightPluginTest;
                        import com.test.host.HostBus;
                        import java.io.File;
                        import java.nio.charset.StandardCharsets;
                        import java.nio.file.Files;
                        public final class QuestFeature {
                            @Awake(LifeCycle.ENABLE)
                            public static void onEnable() throws Exception {
                                String id = TabooLib.activeContext().getPluginId();
                                File cfg = IOKt.releaseResourceFile("config.yml", true, "config.yml", TabooLib.activeContext());
                                String cfgText = new String(Files.readAllBytes(cfg.toPath()), StandardCharsets.UTF_8).trim();
                                LightPluginTest.getEvents().add("ENABLE:" + id + ":" + HostBus.ping(id) + ":" + cfgText);
                            }
                            @Awake(LifeCycle.DISABLE)
                            public static void onDisable() {
                                LightPluginTest.getEvents().add("DISABLE:" + TabooLib.activeContext().getPluginId());
                            }
                        }
                    """.trimIndent()
                ),
                mapOf("config.yml" to "owner: quest\n"),
                extraClasspath = listOf(hostJar)
            )

            val container = LightPluginContainer.of(hostSession.context, dir)
            val results = container.loadAll()
            assertEquals(2, results.size)
            assertTrue(results.all { it.success }, "Expected all light plugins to load: $results")

            val shop = container.get("shop")!!
            val quest = container.get("quest")!!
            assertEquals("2.1.0", shop.version)
            assertEquals("1.0.0", quest.version)
            assertTrue(shop.context.isChild)
            assertSame(hostSession.context, shop.context.parent)

            val hostBusInHost = hostCl.loadClass("com.test.host.HostBus")
            assertSame(hostBusInHost, shop.classLoader.loadClass("com.test.host.HostBus"))
            assertSame(hostBusInHost, quest.classLoader.loadClass("com.test.host.HostBus"))

            assertThrows(ClassNotFoundException::class.java) {
                quest.classLoader.loadClass("com.test.light.shop.ShopFeature")
            }

            assertTrue(events.contains("ENABLE:shop:child=true:host-ack:shop:owner: shop"), "events=$events")
            assertTrue(events.contains("ACTIVE:shop"), "events=$events")
            assertTrue(events.contains("ENABLE:quest:host-ack:quest:owner: quest"), "events=$events")
            assertEquals("owner: shop", File(dir, "shop/config.yml").readText().trim())
            assertEquals("owner: quest", File(dir, "quest/config.yml").readText().trim())

            assertFalse(KernelHooks.getActivePlugins().contains(shop.context))
            assertFalse(KernelHooks.getActivePlugins().contains(quest.context))

            assertFalse(events.any { "RELOAD:" in it })
            repeat(2) { assertTrue(container.reload("shop").success) }
            assertEquals(2, events.count { it == "AWAKE_RELOAD:shop" })
            assertEquals(2, events.count { it == "MAIN_RELOAD:shop" })
            assertEquals(LifeCycle.ACTIVE, container.get("shop")!!.context.currentLifeCycle)
            assertTrue(container.unload("shop").success)
            assertTrue(events.contains("DISABLE:shop"))
            assertNull(container.get("shop"))
            assertNotNull(container.get("quest"))
            assertTrue(shopJar.exists() && questJar.exists())
        } finally {
            hostSession.lifeCycle(LifeCycle.DISABLE)
            hostCl.close()
        }
        assertTrue(events.contains("DISABLE:quest"), "Host close must cascade-disable remaining light plugins: $events")
        assertNull(LightPluginContainer.find("ServerCore"))
    }

    @Test
    fun testWindowsSafeOverwriteAndInPlaceHotReloadCollectsOldClassLoader() {
        events.clear()
        val hostJar = buildEmptyMarkerJar(tempDir.resolve("ReloadHost.jar").toFile(), "com/test/reloadhost/Anchor")
        val hostData = tempDir.resolve("reload-host-data").toFile().apply { mkdirs() }
        val hostCl = ChildFirstCL(arrayOf(hostJar.toURI().toURL()), javaClass.classLoader)
        val hostPlugin = createMockPlugin("ReloadHost", hostData)
        val hostSession = BukkitRuntime.createAndAttach(hostPlugin, "ReloadHost", "1.0.0", hostData, hostJar, hostCl, "com.test.reloadhost")
        try {
            hostSession.lifeCycle(LifeCycle.CONST); hostSession.lifeCycle(LifeCycle.INIT); hostSession.lifeCycle(LifeCycle.LOAD); hostSession.lifeCycle(LifeCycle.ENABLE); hostSession.lifeCycle(LifeCycle.ACTIVE)
            val dir = File(hostData, "light-plugins").apply { mkdirs() }
            val targetJar = File(dir, "live-shop.jar")
            val container = LightPluginContainer.of(hostSession.context, dir)

            val oldClRef = runHotReloadAndReleaseOldRef(container, targetJar)
            forceGcUntilCollected(oldClRef)
            assertNull(oldClRef.get(), "Old LightPluginClassLoader must be garbage-collected after hot reload")
            assertTrue(events.contains("V1:ENABLE"))
            assertTrue(events.contains("V1:DISABLE"))
            assertTrue(events.contains("V2:ENABLE"))
            assertEquals("2.0.0", container.get("live-shop")?.version)
        } finally {
            hostSession.lifeCycle(LifeCycle.DISABLE)
            hostCl.close()
        }
    }

    private fun runHotReloadAndReleaseOldRef(container: LightPluginContainer, targetJar: File): WeakReference<ClassLoader> {
        compileJar(
            tempDir.resolve("live-v1").toFile(),
            targetJar,
            mapOf(
                "com/test/live/LiveShop.java" to """
                    package com.test.live;
                    import taboolib.common.LifeCycle;
                    import taboolib.common.platform.Awake;
                    import taboolib.platform.LightPluginTest;
                    public final class LiveShop {
                        @Awake(LifeCycle.ENABLE) public static void onEnable() { LightPluginTest.getEvents().add("V1:ENABLE"); }
                        @Awake(LifeCycle.DISABLE) public static void onDisable() { LightPluginTest.getEvents().add("V1:DISABLE"); }
                    }
                """.trimIndent()
            ),
            mapOf("plugin.yml" to "name: live-shop\nversion: 1.0.0\nmain: com.test.live.boot.BukkitPlugin\n")
        )
        val r1 = container.load(targetJar)
        assertTrue(r1.success, r1.message)
        val oldClRef = WeakReference<ClassLoader>(r1.plugin!!.classLoader)

        compileJar(
            tempDir.resolve("live-v2").toFile(),
            targetJar,
            mapOf(
                "com/test/live/LiveShop.java" to """
                    package com.test.live;
                    import taboolib.common.LifeCycle;
                    import taboolib.common.platform.Awake;
                    import taboolib.platform.LightPluginTest;
                    public final class LiveShop {
                        @Awake(LifeCycle.ENABLE) public static void onEnable() { LightPluginTest.getEvents().add("V2:ENABLE"); }
                        @Awake(LifeCycle.DISABLE) public static void onDisable() { LightPluginTest.getEvents().add("V2:DISABLE"); }
                    }
                """.trimIndent()
            ),
            mapOf("plugin.yml" to "name: live-shop\nversion: 2.0.0\nmain: com.test.live.boot.BukkitPlugin\n")
        )
        val r2 = container.reload("live-shop")
        assertTrue(r2.success, r2.message)
        return oldClRef
    }

    @Test
    fun testDependsTopologicalSortCascadeReloadAndAtomicFailureRollback() {
        events.clear()
        val hostJar = buildEmptyMarkerJar(tempDir.resolve("TopoHost.jar").toFile(), "com/test/topo/Anchor")
        val hostData = tempDir.resolve("topo-host-data").toFile().apply { mkdirs() }
        val hostCl = ChildFirstCL(arrayOf(hostJar.toURI().toURL()), javaClass.classLoader)
        val hostPlugin = createMockPlugin("TopoHost", hostData)
        val hostSession = BukkitRuntime.createAndAttach(hostPlugin, "TopoHost", "1.0.0", hostData, hostJar, hostCl, "com.test.topo")
        try {
            hostSession.lifeCycle(LifeCycle.CONST); hostSession.lifeCycle(LifeCycle.INIT); hostSession.lifeCycle(LifeCycle.LOAD); hostSession.lifeCycle(LifeCycle.ENABLE); hostSession.lifeCycle(LifeCycle.ACTIVE)
            val dir = File(hostData, "light-plugins").apply { mkdirs() }

            compileJar(
                tempDir.resolve("topo-base").toFile(),
                File(dir, "z-base.jar"),
                mapOf(
                    "com/test/topo/BaseLight.java" to """
                        package com.test.topo;
                        import taboolib.common.LifeCycle;
                        import taboolib.common.platform.Awake;
                        import taboolib.platform.LightPluginTest;
                        public final class BaseLight {
                            @Awake(LifeCycle.ENABLE) public static void onEnable() { LightPluginTest.getEvents().add("EN:base"); }
                            @Awake(LifeCycle.DISABLE) public static void onDisable() { LightPluginTest.getEvents().add("DIS:base"); }
                        }
                    """.trimIndent()
                ),
                mapOf("plugin.yml" to "name: base\nversion: 1.0.0\nmain: com.test.topo.boot.BukkitPlugin\n")
            )
            compileJar(
                tempDir.resolve("topo-child").toFile(),
                File(dir, "a-child.jar"),
                mapOf(
                    "com/test/topo/ChildLight.java" to """
                        package com.test.topo;
                        import taboolib.common.LifeCycle;
                        import taboolib.common.platform.Awake;
                        import taboolib.platform.LightPluginTest;
                        public final class ChildLight {
                            @Awake(LifeCycle.ENABLE) public static void onEnable() { LightPluginTest.getEvents().add("EN:child"); }
                            @Awake(LifeCycle.DISABLE) public static void onDisable() { LightPluginTest.getEvents().add("DIS:child"); }
                        }
                    """.trimIndent()
                ),
                mapOf("plugin.yml" to "name: child\nversion: 1.0.0\nmain: com.test.topo.boot.BukkitPlugin\ndepend: [base]\n")
            )
            buildEmptyMarkerJar(File(dir, "cyc1.jar"), "com/test/topo/Cyc1", mapOf("plugin.yml" to "name: cyc1\nversion: 1.0.0\nmain: com.test.topo.Cyc1\ndepend: [cyc2]\n"))
            buildEmptyMarkerJar(File(dir, "cyc2.jar"), "com/test/topo/Cyc2", mapOf("plugin.yml" to "name: cyc2\nversion: 1.0.0\nmain: com.test.topo.Cyc2\ndepend: [cyc1]\n"))
            compileJar(
                tempDir.resolve("topo-broken").toFile(),
                File(dir, "broken.jar"),
                mapOf(
                    "com/test/topo/BrokenLight.java" to """
                        package com.test.topo;
                        import taboolib.common.platform.Plugin;
                        public final class BrokenLight extends Plugin {
                            @Override
                            public void onEnable() {
                                throw new IllegalStateException("intentional-boom");
                            }
                        }
                    """.trimIndent()
                ),
                mapOf("plugin.yml" to "name: broken\nversion: 1.0.0\nmain: com.test.topo.boot.BukkitPlugin\n")
            )

            val container = LightPluginContainer.of(hostSession.context, dir)
            val byId = container.loadAll().associateBy { it.id }
            assertTrue(byId["base"]!!.success)
            assertTrue(byId["child"]!!.success)
            assertFalse(byId["cyc1"]!!.success)
            assertFalse(byId["cyc2"]!!.success)
            assertFalse(byId["broken"]!!.success)
            assertNull(container.get("broken"))

            assertEquals(listOf("EN:base", "EN:child"), events.toList())
            assertFalse(container.unload("base").success)

            // 验证旧版 6.3 legacy 模式 JAR 会被清晰拒绝，不会静默坏加载
            val legacyJar = buildEmptyMarkerJar(
                File(dir, "old63.jar"),
                "com/test/topo/Old63",
                mapOf(
                    "plugin.yml" to "name: old63\nversion: 1.0.0\nmain: com.test.topo.Old63\n",
                    "META-INF/taboolib/manifest.properties" to "runtime-mode=legacy\nversion=6.3.0\n"
                )
            )
            val legacyRes = container.load(legacyJar)
            assertFalse(legacyRes.success)
            assertTrue(legacyRes.message.contains("runtime-mode=legacy"), legacyRes.message)

            events.clear()
            assertTrue(container.reload("base").success)
            assertEquals(listOf("DIS:child", "DIS:base", "EN:base", "EN:child"), events.toList())
        } finally {
            hostSession.lifeCycle(LifeCycle.DISABLE)
            hostCl.close()
        }
    }

    @Test
    fun testHundredLightPluginsSingleHostHotReloadAndZeroClassLoaderLeak() {
        val hostJar = buildEmptyMarkerJar(tempDir.resolve("ScaleHost.jar").toFile(), "com/test/scale/Anchor")
        val hostData = tempDir.resolve("scale-host-data").toFile().apply { mkdirs() }
        val dir = File(hostData, "light-plugins").apply { mkdirs() }
        val count = 100
        for (i in 0 until count) {
            val id = "lp-%03d".format(i)
            buildEmptyMarkerJar(
                File(dir, "$id.jar"),
                "com/test/scale/Feature$i",
                mapOf("plugin.yml" to "name: $id\nversion: 1.0.$i\nmain: com.test.scale.Feature$i\n")
            )
        }

        val clRefs = runHundredLightPluginsCycle(hostJar, hostData, dir, count)
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline && clRefs.any { it.get() != null }) {
            System.gc()
            Thread.sleep(60)
        }
        val leaked = clRefs.count { it.get() != null }
        assertEquals(0, leaked, "Expected 0 leaked LightPluginClassLoader out of ${clRefs.size}, leaked=$leaked")
        assertEquals(0, File(dir, ".runtime").listFiles()?.size ?: 0)
    }

    private fun runHundredLightPluginsCycle(
        hostJar: File,
        hostData: File,
        dir: File,
        count: Int,
    ): List<WeakReference<ClassLoader>> {
        val refs = ArrayList<WeakReference<ClassLoader>>(count + 20)
        val hostCl = ChildFirstCL(arrayOf(hostJar.toURI().toURL()), javaClass.classLoader)
        val hostPlugin = createMockPlugin("ScaleHost", hostData)
        val hostSession = BukkitRuntime.createAndAttach(hostPlugin, "ScaleHost", "1.0.0", hostData, hostJar, hostCl, "com.test.scale")
        try {
            hostSession.lifeCycle(LifeCycle.CONST); hostSession.lifeCycle(LifeCycle.INIT); hostSession.lifeCycle(LifeCycle.LOAD); hostSession.lifeCycle(LifeCycle.ENABLE); hostSession.lifeCycle(LifeCycle.ACTIVE)
            val container = LightPluginContainer.of(hostSession.context, dir)

            val t0 = System.nanoTime()
            val loadResults = container.loadAll()
            val loadMs = (System.nanoTime() - t0) / 1_000_000L
            assertEquals(count, loadResults.size)
            assertTrue(loadResults.all { it.success })
            assertEquals(count, container.list().size)
            container.list().forEach { refs += WeakReference<ClassLoader>(it.classLoader) }

            val bstatsThreads = Thread.getAllStackTraces().keys.count { it.name == "bStats-Metrics" }
            assertTrue(bstatsThreads <= 1, "100 light plugins must never spawn extra bStats threads (found $bstatsThreads)")

            for (i in 0 until 20) {
                val id = "lp-%03d".format(i * 5)
                val res = container.reload(id)
                assertTrue(res.success, res.message)
                refs += WeakReference<ClassLoader>(res.plugin!!.classLoader)
            }
            println("[LightPluginTest] Loaded $count light plugins in ${loadMs}ms and hot-reloaded 20 cleanly.")
        } finally {
            hostSession.lifeCycle(LifeCycle.DISABLE)
            hostCl.close()
        }
        return refs
    }

    @Test
    fun testDeclaredDependencyEventsSurviveReloadWithoutSharingResources() {
        val hostJar = buildEmptyMarkerJar(tempDir.resolve("EventHost.jar").toFile(), "com/test/eventhost/Anchor")
        val dir = tempDir.resolve("events").toFile().apply { mkdirs() }
        val provider = compileJar(
            tempDir.resolve("source").toFile(), File(dir, "source.jar"),
            mapOf("example/source/Change.java" to """
                package example.source;
                public final class Change extends taboolib.common.event.InternalEvent {
                    public static final class Nested extends taboolib.common.event.InternalEvent {}
                }
            """.trimIndent()),
            mapOf("plugin.yml" to "name: source\nversion: 1.0\nmain: example.source.boot.BukkitPlugin\n")
        )
        compileJar(
            tempDir.resolve("consumer").toFile(), File(dir, "consumer.jar"),
            mapOf("example/consumer/Observer.java" to """
                package example.consumer;
                import taboolib.common.platform.event.*;
                import taboolib.platform.LightPluginTest;
                public final class Observer {
                    @SubscribeEvent public static void direct(example.source.Change event) {
                        LightPluginTest.getEvents().add("direct");
                    }
                    @SubscribeEvent(bind="example.source.Change${'$'}Nested") public static void optional(OptionalEvent event) {
                        LightPluginTest.getEvents().add("optional");
                    }
                }
            """.trimIndent()),
            mapOf("plugin.yml" to "name: consumer\nversion: 1.0\nmain: example.consumer.boot.BukkitPlugin\ndepend: [source]\n"),
            extraClasspath = listOf(provider)
        )
        buildEmptyMarkerJar(File(dir, "sibling.jar"), "example/sibling/Anchor",
            mapOf("plugin.yml" to "name: sibling\nversion: 1.0\nmain: example.sibling.boot.BukkitPlugin\n"))
        val data = tempDir.resolve("data").toFile().apply { mkdirs() }
        ChildFirstCL(arrayOf(hostJar.toURI().toURL()), javaClass.classLoader).use { loader ->
            // 空插件列表会跳过 Bukkit 资源快筛，测试宿主也要使用真实的 URLClassLoader。
            val plugin = createMockPlugin("EventHost", data, loader)
            val host = BukkitRuntime.createAndAttach(plugin, "EventHost", "1.0", data, hostJar, loader, "com.test.eventhost")
            SharedBukkitPlatformTest.registeredPlugins.add(plugin)
            try {
                host.lifeCycle(LifeCycle.CONST); host.lifeCycle(LifeCycle.INIT); host.lifeCycle(LifeCycle.LOAD); host.lifeCycle(LifeCycle.ENABLE); host.lifeCycle(LifeCycle.ACTIVE)
                val container = LightPluginContainer.of(host.context, dir)
                assertEquals(3, container.loadAll().count { it.success })
                val old = checkDependencyEvents(container)
                assertTrue(container.reload("source").success)
                checkDependencyEvents(container)
                forceGcUntilCollected(old)
                assertNull(old.get(), "Unloaded event classes must not keep the provider alive")
            } finally {
                SharedBukkitPlatformTest.registeredPlugins.remove(plugin)
                host.lifeCycle(LifeCycle.DISABLE)
            }
        }
    }

    private fun checkDependencyEvents(container: LightPluginContainer): WeakReference<ClassLoader> {
        val provider = container.get("source")!!.classLoader
        val consumer = container.get("consumer")!!.classLoader
        val sibling = BukkitListener(container.get("sibling")!!.context)
        events.clear()
        for (name in listOf("example.source.Change", "example.source.Change\$Nested")) {
            assertFalse(sibling.canResolveEventClass(name))
            assertNull(consumer.getResource(name.replace('.', '/') + ".class"))
            val type = provider.loadClass(name)
            assertSame(type, consumer.loadClass(name))
            (type.getConstructor().newInstance() as taboolib.common.event.InternalEvent).call()
        }
        assertEquals(listOf("direct", "optional"), events.toList())
        return WeakReference(provider)
    }

    @Test
    fun testTransitiveModuleDependenciesRealCrossPluginApiAndCascadeHotReloadZeroLeak() {
        events.clear()
        val hostJar = buildEmptyMarkerJar(tempDir.resolve("DepHost.jar").toFile(), "com/test/dephost/Anchor")
        val hostData = tempDir.resolve("dep-host-data").toFile().apply { mkdirs() }
        val dir = File(hostData, "light-plugins").apply { mkdirs() }
        val hostCl = ChildFirstCL(arrayOf(hostJar.toURI().toURL()), javaClass.classLoader)
        val hostPlugin = createMockPlugin("DepHost", hostData)
        val hostSession = BukkitRuntime.createAndAttach(hostPlugin, "DepHost", "1.0.0", hostData, hostJar, hostCl, "com.test.dephost")
        try {
            hostSession.lifeCycle(LifeCycle.CONST); hostSession.lifeCycle(LifeCycle.INIT); hostSession.lifeCycle(LifeCycle.LOAD); hostSession.lifeCycle(LifeCycle.ENABLE); hostSession.lifeCycle(LifeCycle.ACTIVE)
            val container = LightPluginContainer.of(hostSession.context, dir)

            val oldRefs = runTransitiveDependencyCascadeReload(container, dir)
            val deadline = System.currentTimeMillis() + 6_000L
            while (System.currentTimeMillis() < deadline && oldRefs.any { it.get() != null }) {
                System.gc()
                Thread.sleep(50)
            }
            assertEquals(0, oldRefs.count { it.get() != null }, "All 3 old LightPluginClassLoaders must be GC'd after cascade reload")

            val newEconomy = container.get("economy")!!
            val newShop = container.get("shop")!!
            val newVip = container.get("vip-shop")!!
            assertEquals("2.0.0", newEconomy.version)
            assertSame(
                newEconomy.classLoader.loadClass("com.test.dep.economy.EconomyApi"),
                newShop.classLoader.loadClass("com.test.dep.economy.EconomyApi")
            )
            assertSame(
                newEconomy.classLoader.loadClass("com.test.dep.economy.EconomyApi"),
                newVip.classLoader.loadClass("com.test.dep.economy.EconomyApi")
            )
        } finally {
            hostSession.lifeCycle(LifeCycle.DISABLE)
            hostCl.close()
        }
    }

    private fun runTransitiveDependencyCascadeReload(
        container: LightPluginContainer,
        dir: File,
    ): List<WeakReference<ClassLoader>> {
        val econJar = File(dir, "economy.jar")
        val shopJar = File(dir, "shop.jar")
        val vipJar = File(dir, "vip-shop.jar")
        val isoJar = File(dir, "isolated.jar")

        compileJar(
            tempDir.resolve("dep-econ-v1").toFile(),
            econJar,
            mapOf(
                "com/test/dep/economy/EconomyApi.java" to """
                    package com.test.dep.economy;
                    import taboolib.common.LifeCycle;
                    import taboolib.common.platform.Awake;
                    import taboolib.platform.LightPluginTest;
                    public final class EconomyApi {
                        public static String currency() { return "GOLD"; }
                        public static int rate() { return 10; }
                        @Awake(LifeCycle.ENABLE) public static void onEnable() {
                            LightPluginTest.getEvents().add("EN:economy:" + currency() + ":" + rate());
                        }
                        @Awake(LifeCycle.DISABLE) public static void onDisable() {
                            LightPluginTest.getEvents().add("DIS:economy");
                        }
                    }
                """.trimIndent()
            ),
            mapOf("plugin.yml" to "name: economy\nversion: 1.0.0\nmain: com.test.dep.economy.boot.BukkitPlugin\n")
        )
        compileJar(
            tempDir.resolve("dep-shop").toFile(),
            shopJar,
            mapOf(
                "com/test/dep/shop/ShopApi.java" to """
                    package com.test.dep.shop;
                    import com.test.dep.economy.EconomyApi;
                    import taboolib.common.LifeCycle;
                    import taboolib.common.platform.Awake;
                    import taboolib.platform.LightPluginTest;
                    public final class ShopApi {
                        public static String quote() { return EconomyApi.currency() + ":" + EconomyApi.rate(); }
                        @Awake(LifeCycle.ENABLE) public static void onEnable() {
                            LightPluginTest.getEvents().add("EN:shop:" + quote());
                        }
                        @Awake(LifeCycle.DISABLE) public static void onDisable() {
                            LightPluginTest.getEvents().add("DIS:shop");
                        }
                    }
                """.trimIndent()
            ),
            mapOf("plugin.yml" to "name: shop\nversion: 1.0.0\nmain: com.test.dep.shop.boot.BukkitPlugin\ndepend: [economy]\n"),
            extraClasspath = listOf(econJar)
        )
        compileJar(
            tempDir.resolve("dep-vip").toFile(),
            vipJar,
            mapOf(
                "com/test/dep/vip/VipShop.java" to """
                    package com.test.dep.vip;
                    import com.test.dep.economy.EconomyApi;
                    import com.test.dep.shop.ShopApi;
                    import taboolib.common.LifeCycle;
                    import taboolib.common.platform.Awake;
                    import taboolib.platform.LightPluginTest;
                    public final class VipShop {
                        @Awake(LifeCycle.ENABLE) public static void onEnable() {
                            LightPluginTest.getEvents().add("EN:vip-shop:" + EconomyApi.currency() + "|" + ShopApi.quote());
                        }
                        @Awake(LifeCycle.DISABLE) public static void onDisable() {
                            LightPluginTest.getEvents().add("DIS:vip-shop");
                        }
                    }
                """.trimIndent()
            ),
            mapOf("plugin.yml" to "name: vip-shop\nversion: 1.0.0\nmain: com.test.dep.vip.boot.BukkitPlugin\ndepend: [shop]\n"),
            extraClasspath = listOf(econJar, shopJar)
        )
        compileJar(
            tempDir.resolve("dep-iso").toFile(),
            isoJar,
            mapOf(
                "com/test/dep/iso/IsolatedLight.java" to """
                    package com.test.dep.iso;
                    import taboolib.common.LifeCycle;
                    import taboolib.common.platform.Awake;
                    import taboolib.platform.LightPluginTest;
                    public final class IsolatedLight {
                        @Awake(LifeCycle.ENABLE) public static void onEnable() {
                            boolean hidden = false;
                            try {
                                Class.forName("com.test.dep.economy.EconomyApi", false, IsolatedLight.class.getClassLoader());
                            } catch (ClassNotFoundException expected) {
                                hidden = true;
                            }
                            LightPluginTest.getEvents().add("EN:isolated:hidden=" + hidden);
                        }
                        @Awake(LifeCycle.DISABLE) public static void onDisable() {
                            LightPluginTest.getEvents().add("DIS:isolated");
                        }
                    }
                """.trimIndent()
            ),
            mapOf("plugin.yml" to "name: isolated\nversion: 1.0.0\nmain: com.test.dep.iso.boot.BukkitPlugin\n")
        )

        val loadRes = container.loadAll()
        assertEquals(4, loadRes.size)
        assertTrue(loadRes.all { it.success })
        assertTrue(events.contains("EN:economy:GOLD:10"))
        assertTrue(events.contains("EN:shop:GOLD:10"))
        assertTrue(events.contains("EN:vip-shop:GOLD|GOLD:10"))
        assertTrue(events.contains("EN:isolated:hidden=true"))

        val oldRefs = listOf(
            WeakReference<ClassLoader>(container.get("economy")!!.classLoader),
            WeakReference<ClassLoader>(container.get("shop")!!.classLoader),
            WeakReference<ClassLoader>(container.get("vip-shop")!!.classLoader),
        )
        val isolatedClBefore = container.get("isolated")!!.classLoader

        events.clear()
        compileJar(
            tempDir.resolve("dep-econ-v2").toFile(),
            econJar,
            mapOf(
                "com/test/dep/economy/EconomyApi.java" to """
                    package com.test.dep.economy;
                    import taboolib.common.LifeCycle;
                    import taboolib.common.platform.Awake;
                    import taboolib.platform.LightPluginTest;
                    public final class EconomyApi {
                        public static String currency() { return "DIAMOND"; }
                        public static int rate() { return 99; }
                        @Awake(LifeCycle.ENABLE) public static void onEnable() {
                            LightPluginTest.getEvents().add("EN:economy:" + currency() + ":" + rate());
                        }
                        @Awake(LifeCycle.DISABLE) public static void onDisable() {
                            LightPluginTest.getEvents().add("DIS:economy");
                        }
                    }
                """.trimIndent()
            ),
            mapOf("plugin.yml" to "name: economy\nversion: 2.0.0\nmain: com.test.dep.economy.boot.BukkitPlugin\n")
        )

        val reloadRes = container.reload("economy")
        assertTrue(reloadRes.success, reloadRes.message)
        assertEquals(
            listOf(
                "DIS:vip-shop",
                "DIS:shop",
                "DIS:economy",
                "EN:economy:DIAMOND:99",
                "EN:shop:DIAMOND:99",
                "EN:vip-shop:DIAMOND|DIAMOND:99",
            ),
            events.toList()
        )
        assertSame(isolatedClBefore, container.get("isolated")!!.classLoader)
        return oldRefs
    }

    @Test
    fun testNativeAutoActivationByFirstPluginZeroLeakHandoffAndDevDispatcher() {
        events.clear()
        val nativeDir = tempDir.resolve("native-light-plugins").toFile().apply { mkdirs() }
        val econJar = File(nativeDir, "economy.jar")
        val shopJar = File(nativeDir, "shop.jar")

        compileJar(
            tempDir.resolve("native-econ").toFile(),
            econJar,
            mapOf(
                "com/test/nativelp/econ/NativeEconomy.java" to """
                    package com.test.nativelp.econ;
                    import taboolib.common.LifeCycle;
                    import taboolib.common.TabooLib;
                    import taboolib.common.platform.Awake;
                    import taboolib.common.platform.function.IOKt;
                    import taboolib.platform.LightPluginTest;
                    public final class NativeEconomy {
                        public static String unit() { return "COIN"; }
                        @Awake(LifeCycle.ENABLE) public static void onEnable() {
                            String host = TabooLib.activeContext().getParent().getPluginId();
                            IOKt.releaseResourceFile("config.yml", true, "config.yml", TabooLib.activeContext());
                            LightPluginTest.getEvents().add("NATIVE:EN:economy:host=" + host);
                        }
                        @Awake(LifeCycle.DISABLE) public static void onDisable() {
                            String host = TabooLib.activeContext().getParent().getPluginId();
                            LightPluginTest.getEvents().add("NATIVE:DIS:economy:host=" + host);
                        }
                    }
                """.trimIndent()
            ),
            mapOf(
                "plugin.yml" to "name: economy\nversion: 1.0.0\nmain: com.test.nativelp.econ.boot.BukkitPlugin\n",
                "config.yml" to "owner: native-economy\n"
            )
        )
        compileJar(
            tempDir.resolve("native-shop").toFile(),
            shopJar,
            mapOf(
                "com/test/nativelp/shop/NativeShop.java" to """
                    package com.test.nativelp.shop;
                    import com.test.nativelp.econ.NativeEconomy;
                    import taboolib.common.LifeCycle;
                    import taboolib.common.TabooLib;
                    import taboolib.common.platform.Awake;
                    import taboolib.platform.LightPluginTest;
                    public final class NativeShop {
                        @Awake(LifeCycle.ENABLE) public static void onEnable() {
                            String host = TabooLib.activeContext().getParent().getPluginId();
                            LightPluginTest.getEvents().add("NATIVE:EN:shop:host=" + host + ":" + NativeEconomy.unit());
                        }
                        @Awake(LifeCycle.DISABLE) public static void onDisable() {
                            String host = TabooLib.activeContext().getParent().getPluginId();
                            LightPluginTest.getEvents().add("NATIVE:DIS:shop:host=" + host);
                        }
                    }
                """.trimIndent()
            ),
            mapOf("plugin.yml" to "name: shop\nversion: 1.0.0\nmain: com.test.nativelp.shop.boot.BukkitPlugin\ndepend: [economy]\n"),
            extraClasspath = listOf(econJar)
        )

        val prevProp = System.getProperty("taboolib.light-plugins")
        System.setProperty("taboolib.light-plugins", nativeDir.absolutePath)
        try {
            val refs = runNativeAutoActivationAndHandoffCycle(nativeDir)
            val deadline = System.currentTimeMillis() + 6_000L
            while (System.currentTimeMillis() < deadline && refs.any { it.get() != null }) {
                System.gc()
                Thread.sleep(50)
            }
            assertEquals(0, refs.count { it.get() != null }, "First plugin CL and all native LightPluginClassLoaders must be GC'd")
            assertNull(LightPluginRuntime.container(), "Native LightPluginContainer must close on KernelHooks.onKernelStop")
        } finally {
            if (prevProp == null) System.clearProperty("taboolib.light-plugins") else System.setProperty("taboolib.light-plugins", prevProp)
        }
    }

    private fun runNativeAutoActivationAndHandoffCycle(nativeDir: File): List<WeakReference<ClassLoader>> {
        val pluginsDir = tempDir.resolve("plugins").toFile().apply { mkdirs() }
        val jarA = buildEmptyMarkerJar(File(pluginsDir, "NativeFirst.jar"), "com/test/nativefirst/Anchor")
        val jarB = buildEmptyMarkerJar(File(pluginsDir, "NativeSecond.jar"), "com/test/nativesecond/Anchor")
        val dataA = File(pluginsDir, "NativeFirst").apply { mkdirs() }
        val dataB = File(pluginsDir, "NativeSecond").apply { mkdirs() }

        var clA: ChildFirstCL? = ChildFirstCL(arrayOf(jarA.toURI().toURL()), javaClass.classLoader)
        val clB = ChildFirstCL(arrayOf(jarB.toURI().toURL()), javaClass.classLoader)
        val refs = ArrayList<WeakReference<ClassLoader>>()
        refs += WeakReference<ClassLoader>(clA!!)

        var sessionA: BukkitRuntime.BukkitSession? =
            BukkitRuntime.createAndAttach(createMockPlugin("NativeFirst", dataA), "NativeFirst", "1.0.0", dataA, jarA, clA!!, "com.test.nativefirst")
        val sessionB =
            BukkitRuntime.createAndAttach(createMockPlugin("NativeSecond", dataB), "NativeSecond", "1.0.0", dataB, jarB, clB, "com.test.nativesecond")
        try {
            // 零手动代码：首个插件启用时经 KernelHooks SPI 自动激活 LightPluginRuntime
            sessionA!!.lifeCycle(LifeCycle.CONST); sessionA.lifeCycle(LifeCycle.INIT); sessionA.lifeCycle(LifeCycle.LOAD); sessionA.lifeCycle(LifeCycle.ENABLE)
            sessionB.lifeCycle(LifeCycle.CONST); sessionB.lifeCycle(LifeCycle.INIT); sessionB.lifeCycle(LifeCycle.LOAD); sessionB.lifeCycle(LifeCycle.ENABLE)
            sessionA.lifeCycle(LifeCycle.ACTIVE)
            sessionB.lifeCycle(LifeCycle.ACTIVE)

            val container = LightPluginRuntime.container()
            assertNotNull(container, "First TabooLib plugin must automatically activate native LightPluginRuntime")
            assertEquals("TabooLib", container!!.containerId)
            assertEquals("NativeFirst", container.hostId)
            assertEquals(pluginsDir, container.dataRoot)
            assertEquals(2, container.list().size)
            assertEquals(File(pluginsDir, "economy"), container.get("economy")!!.dataFolder)
            assertEquals(File(pluginsDir, "shop"), container.get("shop")!!.dataFolder)
            assertEquals("owner: native-economy", File(pluginsDir, "economy/config.yml").readText().trim())
            assertFalse(File(nativeDir, "economy").exists(), "Native light plugin must store data under plugins/, not light-plugins/")
            assertEquals(
                listOf("NATIVE:EN:economy:host=NativeFirst", "NATIVE:EN:shop:host=NativeFirst:COIN"),
                events.toList()
            )
            container.list().forEach { refs += WeakReference<ClassLoader>(it.classLoader) }

            // 验证跨平台 common-dev DevCommandDispatcher 指令执行与补全
            val out = ArrayList<String>()
            val sender = object : ProxyCommandSender {
                override val origin: Any = this
                override val name: String = "console"
                override var isOp: Boolean = true
                override fun isOnline(): Boolean = true
                override fun sendMessage(message: String) { out += message }
                override fun performCommand(command: String): Boolean = false
                override fun hasPermission(permission: String): Boolean = true
            }
            DevCommandDispatcher.execute(listOf("light", "list"), sender)
            assertTrue(out.any { it.contains("LightPlugins in TabooLib (host=NativeFirst) (2)") }, "out=$out")
            assertTrue(DevCommandDispatcher.complete(listOf("light", "reload", "e")).contains("economy"))

            events.clear()
            DevCommandDispatcher.execute(listOf("light", "reload", "economy"), sender)
            assertEquals(
                listOf(
                    "NATIVE:DIS:shop:host=NativeFirst",
                    "NATIVE:DIS:economy:host=NativeFirst",
                    "NATIVE:EN:economy:host=NativeFirst",
                    "NATIVE:EN:shop:host=NativeFirst:COIN",
                ),
                events.toList()
            )
            container.list().forEach { refs += WeakReference<ClassLoader>(it.classLoader) }

            // 卸载首插件 NativeFirst -> KernelHooks.onHostHandoff 自动迁移轻插件至 NativeSecond
            events.clear()
            sessionA.lifeCycle(LifeCycle.DISABLE)
            sessionA = null
            clA!!.close()
            clA = null

            assertSame(container, LightPluginRuntime.container())
            assertEquals("NativeSecond", container.hostId)
            assertEquals(2, container.list().size)
            assertEquals(
                listOf(
                    "NATIVE:DIS:shop:host=NativeFirst",
                    "NATIVE:DIS:economy:host=NativeFirst",
                    "NATIVE:EN:economy:host=NativeSecond",
                    "NATIVE:EN:shop:host=NativeSecond:COIN",
                ),
                events.toList()
            )
            container.list().forEach { refs += WeakReference<ClassLoader>(it.classLoader) }
        } finally {
            sessionA?.lifeCycle(LifeCycle.DISABLE)
            clA?.close()
            sessionB.lifeCycle(LifeCycle.DISABLE)
            clB.close()
        }
        assertTrue(events.contains("NATIVE:DIS:shop:host=NativeSecond"))
        assertTrue(events.contains("NATIVE:DIS:economy:host=NativeSecond"))
        return refs
    }

    @Test
    fun testFileWatcherSurvivesIndividualPluginUnload() {
        val jarA = buildEmptyMarkerJar(tempDir.resolve("fw-a.jar").toFile(), "com/test/fw/A")
        val jarB = buildEmptyMarkerJar(tempDir.resolve("fw-b.jar").toFile(), "com/test/fw/B")
        val dataA = tempDir.resolve("fw-data-a").toFile().apply { mkdirs() }
        val dataB = tempDir.resolve("fw-data-b").toFile().apply { mkdirs() }
        val clA = ChildFirstCL(arrayOf(jarA.toURI().toURL()), javaClass.classLoader)
        val clB = ChildFirstCL(arrayOf(jarB.toURI().toURL()), javaClass.classLoader)
        val sessionA = BukkitRuntime.createAndAttach(createMockPlugin("FwAlpha", dataA), "FwAlpha", "1.0", dataA, jarA, clA, "com.test.fw")
        val sessionB = BukkitRuntime.createAndAttach(createMockPlugin("FwBeta", dataB), "FwBeta", "1.0", dataB, jarB, clB, "com.test.fw")
        val watchedFile = File(dataB, "live.yml").apply { writeText("v: 1\n") }
        val changedLatch = CountDownLatch(1)
        try {
            sessionA.lifeCycle(LifeCycle.CONST); sessionA.lifeCycle(LifeCycle.ENABLE)
            sessionB.lifeCycle(LifeCycle.CONST); sessionB.lifeCycle(LifeCycle.ENABLE)

            val fileA = File(dataA, "a.yml").apply { writeText("a: 1\n") }
            FileWatcher.INSTANCE.addSimpleListener(fileA) {}
            FileWatcher.INSTANCE.addSimpleListener(watchedFile) { changedLatch.countDown() }

            FileWatcher.INSTANCE.removeListener(fileA)
            sessionA.lifeCycle(LifeCycle.DISABLE)
            clA.close()

            Thread.sleep(150)
            Files.write(watchedFile.toPath(), "v: 2\n".toByteArray(StandardCharsets.UTF_8))
            assertTrue(
                changedLatch.await(4, TimeUnit.SECONDS),
                "FileWatcher.INSTANCE must remain alive for plugin B after plugin A unloads"
            )
        } finally {
            FileWatcher.INSTANCE.removeListener(watchedFile)
            sessionB.lifeCycle(LifeCycle.DISABLE)
            clB.close()
        }
    }

    private fun forceGcUntilCollected(ref: WeakReference<ClassLoader>) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline && ref.get() != null) {
            System.gc()
            Thread.sleep(50)
        }
    }

    private fun compileJar(
        workDir: File,
        outJar: File,
        sources: Map<String, String>,
        resources: Map<String, String> = emptyMap(),
        extraClasspath: List<File> = emptyList(),
    ): File {
        val srcDir = File(workDir, "src").apply { mkdirs() }
        val clsDir = File(workDir, "classes").apply { mkdirs() }
        val javaFiles = ArrayList<File>()
        for ((rel, code) in sources) {
            val file = File(srcDir, rel)
            file.parentFile.mkdirs()
            file.writeText(code, StandardCharsets.UTF_8)
            javaFiles += file
        }
        val compiler = ToolProvider.getSystemJavaCompiler() ?: error("JDK javac required")
        val cp = (listOf(System.getProperty("java.class.path")) + extraClasspath.map { it.absolutePath })
            .joinToString(File.pathSeparator)
        compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8).use { fm ->
            val units = fm.getJavaFileObjectsFromFiles(javaFiles)
            val ok = compiler.getTask(null, fm, null, listOf("-classpath", cp, "-d", clsDir.absolutePath), null, units).call()
            assertTrue(ok, "Failed to compile sources for ${outJar.name}")
        }
        outJar.parentFile?.mkdirs()
        JarOutputStream(FileOutputStream(outJar)).use { jos ->
            clsDir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(clsDir).path.replace('\\', '/')
                jos.putNextEntry(JarEntry(rel))
                jos.write(f.readBytes())
                jos.closeEntry()
            }
            for ((path, content) in resources) {
                jos.putNextEntry(JarEntry(path))
                jos.write(content.toByteArray(StandardCharsets.UTF_8))
                jos.closeEntry()
            }
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(outJar, "META-INF/taboolib/index")
        return outJar
    }

    private fun buildEmptyMarkerJar(jarFile: File, internalClassName: String, resources: Map<String, String> = emptyMap()): File {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, internalClassName, null, "java/lang/Object", null)
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
        mv.visitCode()
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(1, 1)
        mv.visitEnd()
        cw.visitEnd()
        jarFile.parentFile?.mkdirs()
        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            jos.putNextEntry(JarEntry("$internalClassName.class"))
            jos.write(cw.toByteArray())
            jos.closeEntry()
            for ((path, content) in resources) {
                jos.putNextEntry(JarEntry(path))
                jos.write(content.toByteArray(StandardCharsets.UTF_8))
                jos.closeEntry()
            }
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(jarFile, "META-INF/taboolib/index")
        return jarFile
    }

    private fun createMockPlugin(name: String, dataFolder: File, loader: ClassLoader = Plugin::class.java.classLoader): Plugin {
        val yaml = "name: $name\nversion: 1.0.0\nmain: com.test.mock.$name\n"
        val desc = PluginDescriptionFile(ByteArrayInputStream(yaml.toByteArray(StandardCharsets.UTF_8)))
        val logger = Logger.getLogger("MockLightHost-$name")
        return Proxy.newProxyInstance(
            loader,
            arrayOf(Plugin::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "getName" -> name
                "getDescription" -> desc
                "getDataFolder" -> dataFolder
                "getLogger" -> logger
                "isEnabled" -> true
                "getServer" -> org.bukkit.Bukkit.getServer()
                "equals" -> proxy === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "MockPlugin($name)"
                else -> null
            }
        } as Plugin
    }
}

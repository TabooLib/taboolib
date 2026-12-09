package taboolib.module.nms

import com.google.gson.JsonObject
import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.SimpleServicesManager
import org.bukkit.scheduler.BukkitScheduler
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.platform.BukkitRuntime
import taboolib.platform.util.PlayerSessionMap
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger

/**
 * 6.5 共享核 `bukkit-nms-stable` 多插件隔离与热重载验收单测：
 * 1. NMSSignListener 多插件 Owner Capture、覆盖后旧插件卸载不误删新插件回调、关闭后禁止执行；
 * 2. NMSScoreboard 按 PluginContext 隔离 PlayerSessionMap，首个调用插件卸载绝不摧毁其他插件的记分板；
 * 3. NMSTranslate 按 `$locale:$category:$key` 隔离多语言缓存，避免中英文串缓存。
 */
class NmsStableIsolationTest {

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setupMockServer() {
        val services = SimpleServicesManager()
        val pm = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PluginManager::class.java)) { _, m, _ ->
            when (m.name) {
                "getPlugins" -> emptyArray<org.bukkit.plugin.Plugin>()
                "getPlugin" -> null
                "isPluginEnabled" -> false
                else -> null
            }
        } as PluginManager
        val scheduler = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(BukkitScheduler::class.java)) { _, m, args ->
            if (m.name == "runTask" && args != null) {
                (args.firstOrNull { it is Runnable } as? Runnable)?.run()
            }
            null
        } as BukkitScheduler
        val serverProxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Server::class.java)) { _, m, _ ->
            when (m.name) {
                "getPluginManager" -> pm
                "getServicesManager" -> services
                "getScheduler" -> scheduler
                "getLogger" -> Logger.getLogger("NmsStableIsolationTest")
                "getName" -> "Paper"
                "getVersion" -> "git-Paper-133 (MC: 1.21.1)"
                "getBukkitVersion" -> "1.21.1-R0.1-SNAPSHOT"
                else -> null
            }
        } as Server
        val serverField = Bukkit::class.java.getDeclaredField("server")
        serverField.isAccessible = true
        serverField.set(null, MockPaperServer(serverProxy))
    }

    private class MockPaperServer(delegate: Server) : Server by delegate

    @Test
    fun testSignListenerOwnerCaptureAndMultiPluginUnloadIsolation() {
        val dataA = tempDir.resolve("sign-a").toFile().apply { mkdirs() }
        val dataB = tempDir.resolve("sign-b").toFile().apply { mkdirs() }
        val jarA = createValidEmptyJar(tempDir.resolve("sign-a.jar").toFile())
        val jarB = createValidEmptyJar(tempDir.resolve("sign-b.jar").toFile())

        val sessionA = BukkitRuntime.createAndAttach(createMockPlugin("SignPluginA", dataA), "SignPluginA", "1.0.0", dataA, jarA, javaClass.classLoader, "com.test.signa")
        val sessionB = BukkitRuntime.createAndAttach(createMockPlugin("SignPluginB", dataB), "SignPluginB", "1.0.0", dataB, jarB, javaClass.classLoader, "com.test.signb")
        val syncExec = object : PlatformExecutor {
            override fun start() {}
            override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
                val task = object : PlatformExecutor.PlatformTask {
                    override fun cancel() {}
                }
                runnable.executor(task)
                return task
            }
        }
        PlatformFactory.registerService<PlatformExecutor>(syncExec, sessionA.context)
        PlatformFactory.registerService<PlatformExecutor>(syncExec, sessionB.context)
        try {
            val hitBy = AtomicReference<String>("")
            val hitLines = AtomicReference<List<String>>(emptyList())

            // 1. 插件 A 注册牌子输入，随后插件 B 覆盖同一玩家的牌子输入
            ScopedContext.runWith(sessionA.context) {
                NMSSignListener.registerCallback("Alex") { lines ->
                    hitBy.set("A:${TabooLib.activeContext().pluginId}")
                    hitLines.set(lines.toList())
                }
            }
            ScopedContext.runWith(sessionB.context) {
                NMSSignListener.registerCallback("Alex") { lines ->
                    hitBy.set("B:${TabooLib.activeContext().pluginId}")
                    hitLines.set(lines.toList())
                }
            }

            // 2. 插件 A 卸载（触发 closeable）：不得误删插件 B 的回调！
            sessionA.context.close()

            // 3. 在“宿主/无上下文”下收到模拟的 ServerboundSignUpdatePacket，应路由给插件 B 并传播 SignPluginB 上下文
            val player = createMockPlayer("Alex", UUID.randomUUID(), "zh_cn")
            val packet = FakeUpdateSignPacket(arrayOf("LINE1", "LINE2", "", ""))
            val event = PacketReceiveEvent(player, FakePacket("ServerboundSignUpdatePacket", packet))
            ScopedContext.runWith(sessionB.context) {
                // 即使当前调用栈不是 B（例如由宿主触发），Owner Capture 也必须恢复 B 的上下文
            }
            NMSSignListener.onReceive(event)

            assertEquals("B:SignPluginB", hitBy.get(), "Sign callback must survive PluginA unload and execute in PluginB's ScopedContext")
            assertEquals(listOf("LINE1", "LINE2", "", ""), hitLines.get())

            // 4. 插件 B 注册新回调后在收到包前先卸载：回调应随 closeable 立即清除，绝不触发
            hitBy.set("")
            ScopedContext.runWith(sessionB.context) {
                NMSSignListener.registerCallback("Alex") {
                    hitBy.set("SHOULD_NOT_FIRE")
                }
            }
            sessionB.context.close()
            NMSSignListener.onReceive(PacketReceiveEvent(player, FakePacket("ServerboundSignUpdatePacket", packet)))
            assertEquals("", hitBy.get(), "Closed plugin's sign callback must be evicted on unload and never fire")
        } finally {
            runCatching { sessionA.context.close() }
            runCatching { sessionB.context.close() }
        }
    }

    @Test
    fun testScoreboardMapIsIsolatedPerPluginContextAndSurvivesFirstPluginUnload() {
        val dataA = tempDir.resolve("sb-a").toFile().apply { mkdirs() }
        val dataB = tempDir.resolve("sb-b").toFile().apply { mkdirs() }
        val jarA = tempDir.resolve("sb-a.jar").toFile().apply { writeBytes(ByteArray(0)) }
        val jarB = tempDir.resolve("sb-b.jar").toFile().apply { writeBytes(ByteArray(0)) }

        val ctxA = PluginContext("ScorePluginA", "1.0.0", dataA, jarA, javaClass.classLoader, createMockPlugin("ScorePluginA", dataA), null)
        val ctxB = PluginContext("ScorePluginB", "1.0.0", dataB, jarB, javaClass.classLoader, createMockPlugin("ScorePluginB", dataB), null)

        val getMapMethod = Class.forName("taboolib.module.nms.NMSScoreboardKt").getDeclaredMethod("getScoreboardMap")
        getMapMethod.isAccessible = true

        try {
            val mapA = ScopedContext.callWith(ctxA) { getMapMethod.invoke(null) as PlayerSessionMap<*> }
            val mapB = ScopedContext.callWith(ctxB) { getMapMethod.invoke(null) as PlayerSessionMap<*> }
            assertNotSame(mapA, mapB, "Each PluginContext must receive an isolated PlayerSessionMap for scoreboards")

            // 首个创建记分板的插件 A 卸载后，插件 B 的 PlayerSessionMap 必须依然活跃可用
            ctxA.close()
            val mapBAfter = ScopedContext.callWith(ctxB) { getMapMethod.invoke(null) as PlayerSessionMap<*> }
            assertSame(mapB, mapBAfter)
            assertFalse(ctxB.isClosed)
        } finally {
            runCatching { ctxA.close() }
            runCatching { ctxB.close() }
        }
    }

    class ScoreboardCaller : java.util.function.Consumer<Player> {
        override fun accept(player: Player) = player.sendScoreboard("title", "line")
    }

    @Test
    fun testUnscopedScoreboardCallResolvesEachPluginOnTheSameWorker() {
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        val fixture = ScoreboardCaller::class.java
        val bytes = fixture.getResourceAsStream("/${fixture.name.replace('.', '/')}.class")!!.use { it.readBytes() }
        val seen = mutableListOf<String>()
        val player = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            require(method.name == "getUniqueId")
            seen += TabooLib.activeContext().pluginId
            UUID.randomUUID() // 未上线的玩家不需要构造 NMS 包。
        } as Player
        try {
            for (id in listOf("First", "Second")) {
                val loader = object : ClassLoader(javaClass.classLoader) {
                    fun defineCaller() = defineClass(fixture.name, bytes, 0, bytes.size)
                }
                val ctx = PluginContext(Any(), id, loader)
                TabooLib.registerContext(loader, ctx)
                try {
                    @Suppress("UNCHECKED_CAST")
                    val caller = loader.defineCaller().getDeclaredConstructor().newInstance() as java.util.function.Consumer<Player>
                    worker.submit {
                        assertNull(ScopedContext.currentOrNull())
                        caller.accept(player)
                        assertNull(ScopedContext.currentOrNull())
                    }.get(5, java.util.concurrent.TimeUnit.SECONDS)
                } finally {
                    TabooLib.unregisterContext(loader, ctx)
                    ctx.close()
                }
            }
            assertEquals(listOf("First", "Second"), seen)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun testNmsTranslateSeparatesCacheKeysByLocale() {
        // 预置语言样本时避开会触发真实网络下载的公开 getter。
        val field = MinecraftLanguage::class.java.getDeclaredField("_files").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val files = field.get(MinecraftLanguage) as ConcurrentHashMap<String, MinecraftLanguage.LanguageFile>
        val prevFiles = HashMap(files)
        try {
            val zhJson = JsonObject().apply { addProperty("block.minecraft.stone", "石头") }
            val enJson = JsonObject().apply { addProperty("block.minecraft.stone", "Stone") }
            files["zh_cn"] = MinecraftLanguage.LanguageFile.FormatJson(File("zh_cn"), zhJson)
            files["en_gb"] = MinecraftLanguage.LanguageFile.FormatJson(File("en_gb"), enJson)

            val resolveMethod = Class.forName("taboolib.module.nms.NMSTranslateKt").getDeclaredMethod("resolveLanguage", Player::class.java)
            resolveMethod.isAccessible = true

            val zhPlayer = createMockPlayer("ZhPlayer", UUID.randomUUID(), "zh_cn")
            val enPlayer = createMockPlayer("EnPlayer", UUID.randomUUID(), "en_us")

            @Suppress("UNCHECKED_CAST")
            val zhResolved = resolveMethod.invoke(null, zhPlayer) as Pair<String, MinecraftLanguage.LanguageFile>
            @Suppress("UNCHECKED_CAST")
            val enResolved = resolveMethod.invoke(null, enPlayer) as Pair<String, MinecraftLanguage.LanguageFile>

            assertEquals("zh_cn", zhResolved.first)
            assertEquals("石头", zhResolved.second["block.minecraft.stone"])
            assertEquals("en_us", enResolved.first)
            assertEquals("Stone", enResolved.second["block.minecraft.stone"])
            assertNotEquals(zhResolved.first, enResolved.first, "Different player locales must produce distinct cache prefixes")
        } finally {
            files.clear()
            files.putAll(prevFiles)
        }
    }

    private class FakeUpdateSignPacket(@JvmField val lines: Array<String>)

    private class FakePacket(override val name: String, override var source: Any) : Packet() {
        override val fullyName: String = name
        override val nameInMojang: String? = name
        override val nameInSpigot: String? = name
        override fun <T> read(name: String, remap: Boolean): T? {
            @Suppress("UNCHECKED_CAST")
            return if (name == "lines" || name == "b") (source as FakeUpdateSignPacket).lines as T else null
        }

        override fun write(name: String, value: Any?, remap: Boolean) {}

        override fun overwrite(newPacket: Any) {
            source = newPacket
        }
    }

    private fun createValidEmptyJar(file: File): File {
        java.util.jar.JarOutputStream(java.io.FileOutputStream(file)).use { jos ->
            jos.putNextEntry(java.util.jar.JarEntry("META-INF/MANIFEST.MF"))
            jos.write("Manifest-Version: 1.0\n".toByteArray())
            jos.closeEntry()
        }
        return file
    }

    private fun createMockPlugin(name: String, dataFolder: File): org.bukkit.plugin.Plugin {
        val desc = PluginDescriptionFile(name, "1.0.0", "com.test.$name.Main")
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(org.bukkit.plugin.Plugin::class.java)) { _, m, _ ->
            when (m.name) {
                "getName" -> name
                "getDescription" -> desc
                "getDataFolder" -> dataFolder
                "getLogger" -> Logger.getLogger(name)
                "isEnabled" -> true
                "getServer" -> Bukkit.getServer()
                "toString" -> "MockPlugin($name)"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                else -> null
            }
        } as org.bukkit.plugin.Plugin
    }

    private fun createMockPlayer(name: String, uuid: UUID, locale: String): Player {
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { _, m, _ ->
            when (m.name) {
                "getName" -> name
                "getUniqueId" -> uuid
                "getLocale" -> locale
                "isOnline" -> true
                "toString" -> "MockPlayer($name)"
                "hashCode" -> uuid.hashCode()
                "equals" -> false
                else -> null
            }
        } as Player
    }
}

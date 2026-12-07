package taboolib.expansion

import com.zaxxer.hikari.HikariDataSource
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformServices
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.service.PlatformAdapter
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.Location
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type
import java.io.File
import java.lang.reflect.Proxy
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PlayerDatabaseTest {

    @TempDir
    lateinit var tempDir: Path

    private class RecordingTask(
        val runnable: PlatformExecutor.PlatformRunnable,
    ) : PlatformExecutor.PlatformTask {
        val cancelled = AtomicBoolean(false)

        override fun cancel() {
            cancelled.set(true)
        }

        fun tick() {
            if (!cancelled.get()) {
                runnable.executor.invoke(this)
            }
        }
    }

    private class SyncPlatformExecutor : PlatformExecutor {
        val periodicTasks = CopyOnWriteArrayList<RecordingTask>()

        override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
            val task = RecordingTask(runnable)
            if (runnable.period > 0) {
                periodicTasks += task
            } else {
                // Execute one-shot sync/async tasks synchronously so persistence assertions are deterministic
                runnable.executor.invoke(task)
            }
            return task
        }

        override fun start() {
        }

        fun tickAllOnDetachedThread() {
            val errors = CopyOnWriteArrayList<Throwable>()
            val worker = Thread {
                // Ensure no PluginContext is pre-bound on this detached scheduler thread
                assertNull(ScopedContext.currentOrNull())
                periodicTasks.forEach { task ->
                    try {
                        task.tick()
                    } catch (t: Throwable) {
                        errors += t
                    }
                }
            }
            worker.start()
            worker.join(5000)
            if (errors.isNotEmpty()) {
                throw AssertionError("Periodic task threw on detached thread", errors.first())
            }
        }
    }

    private fun mockBukkitPlayer(uuid: UUID, name: String): Player {
        return Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "getUniqueId" -> uuid
                "getName" -> name
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> uuid.hashCode()
                "toString" -> "MockPlayer($name,$uuid)"
                else -> throw UnsupportedOperationException("Unexpected Player.${method.name}")
            }
        } as Player
    }

    private fun mockProxyPlayer(uuid: UUID, name: String): ProxyPlayer {
        return Proxy.newProxyInstance(
            ProxyPlayer::class.java.classLoader,
            arrayOf(ProxyPlayer::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "getUniqueId" -> uuid
                "getName" -> name
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> uuid.hashCode()
                "toString" -> "MockProxyPlayer($name,$uuid)"
                else -> throw UnsupportedOperationException("Unexpected ProxyPlayer.${method.name}")
            }
        } as ProxyPlayer
    }

    private data class PluginFixture(
        val ctx: PluginContext,
        val dataFolder: File,
        val executor: SyncPlatformExecutor,
    ) : AutoCloseable {
        override fun close() {
            runCatching { ctx.close() }
        }
    }

    private fun createPluginFixture(pluginId: String): PluginFixture {
        val folder = tempDir.resolve("plugins/$pluginId").toFile().apply { mkdirs() }
        val jar = File(folder, "$pluginId.jar")
        val cl = URLClassLoader(emptyArray<URL>(), javaClass.classLoader)
        val ctx = PluginContext(pluginId, "1.0.0", folder, jar, cl, Any())
        val executor = SyncPlatformExecutor()

        val io = object : PlatformIO {
            override val pluginId: String = pluginId
            override val pluginVersion: String = "1.0.0"
            override val isPrimaryThread: Boolean = true
            override fun <T> server(): T = error("unsupported")
            override fun info(vararg message: Any?) {}
            override fun severe(vararg message: Any?) {}
            override fun warning(vararg message: Any?) {}
            override fun releaseResourceFile(source: String, target: String, replace: Boolean): File = File(folder, target)
            override fun getJarFile(): File = jar
            override fun getDataFolder(): File = folder
            override fun getPlatformData(): Map<String, Any> = emptyMap()
        }

        val adapter = object : PlatformAdapter {
            override fun console(): ProxyCommandSender = error("unsupported")
            override fun onlinePlayers(): List<ProxyPlayer> = emptyList()
            override fun adaptPlayer(any: Any): ProxyPlayer = when (any) {
                is ProxyPlayer -> any
                is Player -> mockProxyPlayer(any.uniqueId, any.name)
                else -> error("Unsupported player: $any")
            }
            override fun adaptCommandSender(any: Any): ProxyCommandSender = error("unsupported")
            override fun adaptLocation(any: Any): Location = error("unsupported")
            override fun platformLocation(location: Location): Any = error("unsupported")
            override fun allWorlds(): List<String> = emptyList()
        }

        PlatformFactory.bindPlatform(ctx, PlatformServices(io = io, executor = executor, adapter = adapter))
        return PluginFixture(ctx, folder, executor)
    }

    @Test
    fun `dual plugin contexts isolate setupPlayerDatabase data tables and caches for same player UUID`() {
        val pluginA = createPluginFixture("plugin_alpha")
        val pluginB = createPluginFixture("plugin_beta")
        val sharedUuid = UUID.randomUUID()
        val player = mockBukkitPlayer(sharedUuid, "Steve")

        pluginA.use { a ->
            pluginB.use { b ->
                val dbFileA = File(a.dataFolder, "alpha.db")
                val dbFileB = File(b.dataFolder, "beta.db")

                ScopedContext.runWith(a.ctx) {
                    setupPlayerDatabase(dbFileA)
                    player.setupDataContainer()
                    player.getDataContainer()["coins"] = 100
                    player.getDataContainer()["rank"] = "VIP"
                }

                ScopedContext.runWith(b.ctx) {
                    setupPlayerDatabase(dbFileB)
                    player.setupDataContainer()
                    player.getDataContainer()["coins"] = 999
                    player.getDataContainer()["guild"] = "Knights"
                }

                // Verify complete cache and DB isolation across the two PluginContexts
                ScopedContext.runWith(a.ctx) {
                    val containerA = player.getDataContainer()
                    assertEquals("100", containerA["coins"])
                    assertEquals("VIP", containerA["rank"])
                    assertNull(containerA["guild"])
                    assertEquals("plugin_alpha", playerDatabase!!.type.tableVar().name)
                    assertEquals("100", playerDatabase!![sharedUuid.toString(), "coins"])
                    assertNull(playerDatabase!![sharedUuid.toString(), "guild"])
                }

                ScopedContext.runWith(b.ctx) {
                    val containerB = player.getDataContainer()
                    assertEquals("999", containerB["coins"])
                    assertEquals("Knights", containerB["guild"])
                    assertNull(containerB["rank"])
                    assertEquals("plugin_beta", playerDatabase!!.type.tableVar().name)
                    assertEquals("999", playerDatabase!![sharedUuid.toString(), "coins"])
                    assertNull(playerDatabase!![sharedUuid.toString(), "rank"])
                }
            }
        }
    }

    @Test
    fun `dirty delayed update flushes when due empty value deletes and quit reloads cleanly`() {
        val plugin = createPluginFixture("plugin_persist")
        val uuid = UUID.randomUUID()
        val player = mockBukkitPlayer(uuid, "Alex")

        plugin.use { p ->
            val dbFile = File(p.dataFolder, "persist.db")

            ScopedContext.runWith(p.ctx) {
                setupPlayerDatabase(dbFile, "custom_player_data")
                player.setupDataContainer()
                val container = player.getDataContainer()

                // Immediate write persists right away
                container["level"] = 5
                assertEquals("5", playerDatabase!![uuid.toString(), "level"])

                // Delayed dirty write should stay in cache and updateMap until due time
                container.setDelayed("exp", 420, 120, TimeUnit.MILLISECONDS)
                assertEquals("420", container["exp"])
                assertTrue(container.updateMap.containsKey("exp"))
            }

            // Tick immediately from a detached thread: must NOT flush before delay elapses
            p.executor.tickAllOnDetachedThread()
            ScopedContext.runWith(p.ctx) {
                assertNull(playerDatabase!![uuid.toString(), "exp"])
                assertTrue(player.getDataContainer().updateMap.containsKey("exp"))
            }

            // Wait past delay and tick from a detached thread (verifies ScopedContext restoration)
            Thread.sleep(160)
            p.executor.tickAllOnDetachedThread()

            ScopedContext.runWith(p.ctx) {
                val container = player.getDataContainer()
                assertFalse(container.updateMap.containsKey("exp"))
                assertEquals("420", playerDatabase!![uuid.toString(), "exp"])

                // Setting empty string deletes from both cache and DB
                container["level"] = ""
                assertNull(container["level"])
                assertNull(playerDatabase!![uuid.toString(), "level"])

                // Simulate player quit: release cache
                player.releaseDataContainer()
                assertFalse(playerDataContainer.containsKey(uuid))
                assertThrows(IllegalStateException::class.java) {
                    player.getDataContainer()
                }

                // Re-join: fresh container reloads persisted data from SQLite
                player.setupDataContainer()
                val reloaded = player.getDataContainer()
                assertEquals("420", reloaded["exp"])
                assertNull(reloaded["level"])
            }
        }
    }

    @Test
    fun `unloading plugin A closes its datasource and clears state while plugin B continues operating`() {
        val pluginA = createPluginFixture("plugin_unload_a")
        val pluginB = createPluginFixture("plugin_unload_b")
        val uuid = UUID.randomUUID()
        val player = mockBukkitPlayer(uuid, "Notch")

        pluginA.use { a ->
            pluginB.use { b ->
                val dsA = ScopedContext.callWith(a.ctx) {
                    setupPlayerDatabase(File(a.dataFolder, "a.db"))
                    player.setupDataContainer()
                    player.getDataContainer()["k"] = "alpha-v1"
                    playerDatabase!!.dataSource as HikariDataSource
                }

                val dsB = ScopedContext.callWith(b.ctx) {
                    setupPlayerDatabase(File(b.dataFolder, "b.db"))
                    player.setupDataContainer()
                    player.getDataContainer()["k"] = "beta-v1"
                    playerDatabase!!.dataSource as HikariDataSource
                }

                val containerMapRefA = ScopedContext.callWith(a.ctx) { playerDataContainer }
                assertTrue(containerMapRefA.containsKey(uuid))
                assertFalse(dsA.isClosed)
                assertFalse(dsB.isClosed)

                // Unload plugin A
                a.ctx.close()

                // Plugin A datasource is closed, container state cleared, periodic tasks self-cancel
                assertTrue(dsA.isClosed)
                assertTrue(containerMapRefA.isEmpty())
                a.executor.tickAllOnDetachedThread()
                assertTrue(a.executor.periodicTasks.all { it.cancelled.get() })

                // Plugin B remains completely operational
                assertFalse(dsB.isClosed)
                ScopedContext.runWith(b.ctx) {
                    val containerB = player.getDataContainer()
                    assertEquals("beta-v1", containerB["k"])
                    containerB["k"] = "beta-v2"
                    containerB["extra"] = "alive"

                    player.releaseDataContainer()
                    player.setupDataContainer()
                    assertEquals("beta-v2", player.getDataContainer()["k"])
                    assertEquals("alive", player.getDataContainer()["extra"])
                }
            }
        }
    }

    @Test
    fun `multiple handler listener and auto data container isolate per plugin context and handle join quit`() {
        val pluginA = createPluginFixture("plugin_mh_a")
        val pluginB = createPluginFixture("plugin_mh_b")
        val uuid = UUID.randomUUID()
        val player = mockBukkitPlayer(uuid, "Herobrine")

        pluginA.use { a ->
            pluginB.use { b ->
                val confA = Configuration.empty(Type.YAML)
                val confB = Configuration.empty(Type.YAML)

                val handlerA = ScopedContext.callWith(a.ctx) {
                    MultipleHandler(confA, table = "mh_a", dataFile = "mh_a.db", autoHook = true, syncTick = 20L)
                }
                val handlerB = ScopedContext.callWith(b.ctx) {
                    MultipleHandler(confB, table = "mh_b", dataFile = "mh_b.db", autoHook = true, syncTick = 20L)
                }

                // Hooks list is isolated per PluginContext
                ScopedContext.runWith(a.ctx) {
                    assertEquals(1, MultipleHandlerListener.hooks.size)
                    assertSame(handlerA, MultipleHandlerListener.hooks.first())
                    MultipleHandlerListener.onPlayerJoin(PlayerJoinEvent(player, "joined"))
                    handlerA.getDataContainer(uuid.toString())["role"] = "miner"
                }

                ScopedContext.runWith(b.ctx) {
                    assertEquals(1, MultipleHandlerListener.hooks.size)
                    assertSame(handlerB, MultipleHandlerListener.hooks.first())
                    // Plugin B has not received join yet -> handlerB must not have player's container
                    assertFalse(handlerB.databaseContainer.containsKey(uuid.toString()))
                    MultipleHandlerListener.onPlayerJoin(PlayerJoinEvent(player, "joined"))
                    handlerB.getDataContainer(uuid.toString())["role"] = "builder"
                }

                // Quit on plugin A only removes plugin A's container
                ScopedContext.runWith(a.ctx) {
                    MultipleHandlerListener.onPlayerQuit(PlayerQuitEvent(player, "quit"))
                    assertFalse(handlerA.databaseContainer.containsKey(uuid.toString()))
                }
                assertEquals("builder", handlerB.getDataContainer(uuid.toString())["role"])

                // AutoDataContainer direct write & periodic sync from external DB mutation
                ScopedContext.runWith(b.ctx) {
                    val auto = handlerB.getAutoDataContainer(uuid.toString())
                    auto["hp"] = 20
                    assertEquals("20", handlerB.database[uuid.toString(), "hp"])

                    // Mutate DB externally, then tick periodic sync on detached thread
                    handlerB.database[uuid.toString(), "hp"] = "15"
                }
                b.executor.tickAllOnDetachedThread()
                assertEquals("15", handlerB.getAutoDataContainer(uuid.toString())["hp"])

                // Unload plugin A cancels its MultipleHandler sync task without affecting plugin B
                a.ctx.close()
                a.executor.tickAllOnDetachedThread()
                assertTrue(a.executor.periodicTasks.all { it.cancelled.get() })
                assertTrue(b.executor.periodicTasks.none { it.cancelled.get() })
            }
        }
    }

    @Test
    fun `player database subclass and database query helpers work end to end`() {
        val plugin = createPluginFixture("plugin_helpers")
        val u1 = UUID.randomUUID()
        val u2 = UUID.randomUUID()

        class CustomPlayerDb : PlayerDatabase()

        plugin.use { p ->
            ScopedContext.runWith(p.ctx) {
                setupPlayerDatabase(File(p.dataFolder, "helpers.db"), "helpers_tbl")
                u1.setupPlayerDataContainer()
                u2.setupPlayerDataContainer()

                val c1 = u1.getPlayerDataContainer()
                val c2 = u2.getPlayerDataContainer()
                c1["title-1"] = "Champion"
                c1["title-2"] = "Explorer"
                c1["team"] = "red"
                c2["team"] = "red"

                // forcedSet with sync updates both DB and cached container
                c1.forcedSet(u2.toString(), "bonus", 77, sync = true)
                assertEquals("77", c2["bonus"])
                assertEquals("77", playerDatabase!!.getValue(u2.toString(), "bonus"))

                val redUsers = playerDatabase!!.getUserList("team", "red").toSet()
                assertEquals(setOf(u1.toString(), u2.toString()), redUsers)

                val byTeam = playerDatabase!!.getListByKey("team")
                assertEquals(mapOf(u1.toString() to "red", u2.toString() to "red"), byTeam)

                val titles = playerDatabase!!.getLikeKeyList(u1.toString(), "title-")
                assertEquals(mapOf("title-1" to "Champion", "title-2" to "Explorer"), titles)

                // PlayerDatabase abstract subclass
                val customDb = CustomPlayerDb()
                customDb.setupSQLiteDatabase(File(p.dataFolder, "custom.db"))
                customDb.setupDataContainer(u1)
                customDb.getDataContainer(u1)["greeting"] = "hello"
                customDb.releaseDataContainer(u1)
                assertThrows(IllegalStateException::class.java) { customDb.getDataContainer(u1) }
                customDb.setupDataContainer(u1)
                assertEquals("hello", customDb.getDataContainer(u1)["greeting"])
            }
        }
    }
}

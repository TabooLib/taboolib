package taboolib.expansion

import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformServices
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.*
import java.util.concurrent.TimeUnit

class PlayerRedisDatabaseTest {

    @TempDir
    lateinit var tempDir: Path

    private fun createContext(pluginId: String): Pair<PluginContext, File> {
        val folder = tempDir.resolve("plugins/$pluginId").toFile().apply { mkdirs() }
        val jar = File(folder, "$pluginId.jar")
        val cl = URLClassLoader(emptyArray<URL>(), javaClass.classLoader)
        val ctx = PluginContext(pluginId, "1.0.0", folder, jar, cl, Any())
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
        PlatformFactory.bindPlatform(ctx, PlatformServices(io = io))
        return ctx to folder
    }

    private fun handlerConfig(
        redisHost: String,
        redisPort: Int,
        table: String? = "shared_players",
        redisEnable: Boolean = true,
    ): Configuration {
        val tableLine = if (table != null) "  table: $table" else ""
        return Configuration.loadFromString(
            """
            Database:
              enable: false
            $tableLine
            Redis:
              enable: $redisEnable
              host: $redisHost
              port: $redisPort
              connect: 8
              timeout: 1500
            """.trimIndent(),
            Type.YAML
        )
    }

    @Test
    fun `dual plugin contexts isolate redis key namespaces for same player and same table`() {
        EmbeddedRedisServer().use { server ->
            val (ctxA, _) = createContext("plugin_alpha")
            val (ctxB, _) = createContext("plugin_beta")
            val playerUuid = UUID.randomUUID().toString()

            try {
                val confA = handlerConfig(server.host, server.port, table = "shared_players")
                val confB = handlerConfig(server.host, server.port, table = "shared_players")

                val handlerA = ScopedContext.callWith(ctxA) { RedisDatabaseHandler(confA, dataFile = "a.db") }
                val handlerB = ScopedContext.callWith(ctxB) { RedisDatabaseHandler(confB, dataFile = "b.db") }

                val containerA = ScopedContext.callWith(ctxA) { handlerA.setupRedisDataContainer(playerUuid) }
                val containerB = ScopedContext.callWith(ctxB) { handlerB.setupRedisDataContainer(playerUuid) }

                // Write same key for same player in both plugins
                ScopedContext.runWith(ctxA) {
                    containerA["coins"] = 100
                    containerA["rank"] = "VIP"
                }
                ScopedContext.runWith(ctxB) {
                    containerB["coins"] = 999
                    containerB["guild"] = "Dragons"
                }

                // Read triggers cache-aside population into Redis under plugin-scoped keys
                ScopedContext.runWith(ctxA) {
                    assertEquals("100", containerA["coins"])
                    assertEquals("VIP", containerA["rank"])
                    assertNull(containerA["guild"])
                }
                ScopedContext.runWith(ctxB) {
                    assertEquals("999", containerB["coins"])
                    assertEquals("Dragons", containerB["guild"])
                    assertNull(containerB["rank"])
                }

                // Verify exact Redis key namespace isolation on the shared server
                val keyA = "plugin_alpha:shared_players:$playerUuid:coins"
                val keyB = "plugin_beta:shared_players:$playerUuid:coins"
                assertEquals("100", server.rawGet(keyA))
                assertEquals("999", server.rawGet(keyB))

                // Cache-aside check: mutate SQLite directly -> get still returns Redis cached value
                handlerA.database[playerUuid, "coins"] = "150"
                assertEquals("100", ScopedContext.callWith(ctxA) { containerA["coins"] })

                // Writing via containerA invalidates ONLY plugin A's Redis key and updates plugin A's DB
                ScopedContext.runWith(ctxA) { containerA["coins"] = 200 }
                assertNull(server.rawGet(keyA))
                assertEquals("999", server.rawGet(keyB))
                assertEquals("200", ScopedContext.callWith(ctxA) { containerA["coins"] })
                assertEquals("200", server.rawGet(keyA))
                assertEquals("999", ScopedContext.callWith(ctxB) { containerB["coins"] })

                // setDelayed writes ONLY to Redis with expiry, never touches SQLite
                ScopedContext.runWith(ctxA) {
                    containerA.setDelayed("ephemeral", "temp-val", 1, TimeUnit.SECONDS)
                    assertEquals("temp-val", containerA["ephemeral"])
                    assertNull(handlerA.database[playerUuid, "ephemeral"])
                }
                assertEquals("temp-val", server.rawGet("plugin_alpha:shared_players:$playerUuid:ephemeral"))
                assertNull(ScopedContext.callWith(ctxB) { containerB["ephemeral"] })

                Thread.sleep(1150)
                assertNull(ScopedContext.callWith(ctxA) { containerA["ephemeral"] })
            } finally {
                runCatching { ctxA.close() }
                runCatching { ctxB.close() }
            }
        }
    }

    @Test
    fun `config parsing validates required sections respects explicit table override and isolates per-plugin TTL`() {
        EmbeddedRedisServer().use { server ->
            val (ctxA, _) = createContext("cfg_alpha")
            val (ctxB, _) = createContext("cfg_beta")

            try {
                // Missing Database section fails cleanly
                val noDb = Configuration.loadFromString("Redis:\n  enable: false\n", Type.YAML)
                assertThrows(IllegalStateException::class.java) {
                    ScopedContext.runWith(ctxA) { RedisDatabaseHandler(noDb) }
                }

                // Missing Redis section fails cleanly
                val noRedis = Configuration.loadFromString("Database:\n  enable: false\n", Type.YAML)
                assertThrows(IllegalStateException::class.java) {
                    ScopedContext.runWith(ctxA) { RedisDatabaseHandler(noRedis) }
                }

                // Default table falls back to pluginId when omitted in config
                val noTableConf = handlerConfig(server.host, server.port, table = null, redisEnable = false)
                val defaultHandler = ScopedContext.callWith(ctxA) { RedisDatabaseHandler(noTableConf, dataFile = "def.db") }
                assertEquals("cfg_alpha", defaultHandler.table)

                // Regression: explicit constructor table parameter is respected
                val explicitHandler = ScopedContext.callWith(ctxA) {
                    RedisDatabaseHandler(noTableConf, table = "explicit_table", dataFile = "exp.db")
                }
                assertEquals("explicit_table", explicitHandler.table)
                assertEquals("explicit_table", explicitHandler.database.type.tableVar().name)

                // Per-PluginContext TTL configuration isolation
                ScopedContext.runWith(ctxA) {
                    RedisDataContainer.REDIS_SECONDS = 60L
                    RedisDataContainer.REDIS_TIMEOUT = TimeUnit.MINUTES
                }
                ScopedContext.runWith(ctxB) {
                    assertEquals(1800L, RedisDataContainer.REDIS_SECONDS)
                    assertEquals(TimeUnit.SECONDS, RedisDataContainer.REDIS_TIMEOUT)
                }
                ScopedContext.runWith(ctxA) {
                    assertEquals(60L, RedisDataContainer.REDIS_SECONDS)
                    assertEquals(TimeUnit.MINUTES, RedisDataContainer.REDIS_TIMEOUT)
                }

                // Mutating TTL without active PluginContext throws
                assertNull(ScopedContext.currentOrNull())
                assertThrows(IllegalStateException::class.java) {
                    RedisDataContainer.REDIS_SECONDS = 10L
                }
            } finally {
                runCatching { ctxA.close() }
                runCatching { ctxB.close() }
            }
        }
    }

    @Test
    fun `unloading plugin A closes its redis connection and sqlite datasource while plugin B continues working`() {
        EmbeddedRedisServer().use { server ->
            val (ctxA, _) = createContext("unload_alpha")
            val (ctxB, _) = createContext("unload_beta")
            val uuid = UUID.randomUUID().toString()

            try {
                val handlerA = ScopedContext.callWith(ctxA) {
                    RedisDatabaseHandler(handlerConfig(server.host, server.port, table = "tbl"), dataFile = "ua.db")
                }
                val handlerB = ScopedContext.callWith(ctxB) {
                    RedisDatabaseHandler(handlerConfig(server.host, server.port, table = "tbl"), dataFile = "ub.db")
                }

                val dsA = handlerA.database.dataSource as HikariDataSource
                val dsB = handlerB.database.dataSource as HikariDataSource

                ScopedContext.runWith(ctxA) {
                    handlerA.setupRedisDataContainer(uuid)["score"] = 10
                    assertEquals("10", handlerA.getRedisDataContainer(uuid)["score"])
                }
                ScopedContext.runWith(ctxB) {
                    handlerB.setupRedisDataContainer(uuid)["score"] = 20
                    assertEquals("20", handlerB.getRedisDataContainer(uuid)["score"])
                }

                // Unload Plugin A
                ctxA.close()
                assertTrue(dsA.isClosed)
                assertNull(handlerA.connection)
                assertTrue(handlerA.redisDataContainer.isEmpty())

                // Plugin B continues reading & writing Redis + SQLite cleanly
                assertFalse(dsB.isClosed)
                assertNotNull(handlerB.connection)
                ScopedContext.runWith(ctxB) {
                    val cB = handlerB.getRedisDataContainer(uuid)
                    assertEquals("20", cB["score"])
                    cB["score"] = 35
                    assertEquals("35", cB["score"])
                    assertEquals("35", server.rawGet("unload_beta:tbl:$uuid:score"))
                }
            } finally {
                runCatching { ctxA.close() }
                runCatching { ctxB.close() }
            }
        }
    }
}

package taboolib.expansion.tool

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.expansion.EmbeddedRedisServer
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type
import java.io.File
import java.net.ServerSocket
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class RedisCacheTest {

    @TempDir
    lateinit var tempDir: Path

    data class PlayerProfile(
        val name: String,
        val level: Int,
        val title: String = "Novice",
        val tags: List<String> = emptyList(),
        val note: String? = null,
    )

    private fun newContext(id: String): PluginContext {
        val folder = tempDir.resolve("plugins/$id").toFile().apply { mkdirs() }
        val cl = URLClassLoader(emptyArray<URL>(), javaClass.classLoader)
        return PluginContext(id, "1.0.0", folder, File(folder, "$id.jar"), cl, Any())
    }

    private fun redisConfig(enable: Boolean, host: String, port: Int): Configuration {
        return Configuration.loadFromString(
            """
            redis:
              enable: $enable
              host: $host
              port: $port
              connect: 8
              timeout: 1500
            """.trimIndent(),
            Type.YAML
        )
    }

    @Test
    fun `local cache supports permanent -1 keys expiry check sweep object serialization and delPrefix`() {
        val ctx = newContext("cache_local")
        try {
            ScopedContext.runWith(ctx) {
                RedisCache.link(redisConfig(enable = false, host = "127.0.0.1", port = 6379))

                // Permanent key (overTime = -1) must survive check() sweep
                RedisCache.set("perm:k1", "forever")
                RedisCache.setEx("temp:k1", "short-lived", 80, TimeUnit.MILLISECONDS)
                RedisCache.set("temp:k2", "soon-expired")
                RedisCache.setExpire("temp:k2", 80, TimeUnit.MILLISECONDS)

                assertEquals("forever", RedisCache.get("perm:k1"))
                assertEquals("short-lived", RedisCache.get("temp:k1"))
                assertEquals("soon-expired", RedisCache.get("temp:k2"))

                // Wait for TTL expiry and trigger periodic check()
                Thread.sleep(130)
                RedisCache.check()

                assertEquals("forever", RedisCache.get("perm:k1"))
                assertNull(RedisCache.get("temp:k1"))
                assertNull(RedisCache.get("temp:k2"))

                // Jackson-Kotlin object round-trip (defaults, lists, null omission)
                val profile = PlayerProfile(name = "Steve", level = 42, tags = listOf("vip", "builder"))
                RedisCache.setCacheObject("obj:steve", profile)
                val restored = RedisCache.getObject<PlayerProfile>("obj:steve")
                assertEquals(profile, restored)

                // del & delPrefix
                RedisCache.set("batch:1", "a")
                RedisCache.set("batch:2", "b")
                RedisCache.set("keep:1", "c")
                RedisCache.delPrefix("batch:")
                assertNull(RedisCache.get("batch:1"))
                assertNull(RedisCache.get("batch:2"))
                assertEquals("c", RedisCache.get("keep:1"))

                RedisCache.del("keep:1")
                assertNull(RedisCache.get("keep:1"))
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `redis mode supports crud ttl object roundtrip delPrefix reload to local and unreachable fallback`() {
        EmbeddedRedisServer().use { server ->
            val ctx = newContext("cache_redis")
            try {
                ScopedContext.runWith(ctx) {
                    RedisCache.link(redisConfig(enable = true, host = server.host, port = server.port))

                    // Permanent key in Redis has TTL -1
                    RedisCache.set("srv:perm", "stay")
                    assertEquals("stay", RedisCache.get("srv:perm"))
                    assertEquals("stay", server.rawGet("srv:perm"))

                    // Expiring key via setEx
                    RedisCache.setEx("srv:temp", "gone-soon", 1, TimeUnit.SECONDS)
                    assertEquals("gone-soon", RedisCache.get("srv:temp"))
                    Thread.sleep(1150)
                    assertNull(RedisCache.get("srv:temp"))
                    assertEquals("stay", RedisCache.get("srv:perm"))

                    // Object round-trip through Redis JSON
                    val profile = PlayerProfile(name = "Alex", level = 99, title = "Legend", tags = listOf("admin"))
                    RedisCache.setCacheObject("srv:profile:alex", profile, 30, TimeUnit.SECONDS)
                    assertEquals(profile, RedisCache.getObject<PlayerProfile>("srv:profile:alex"))

                    // delPrefix executes Lua SCAN+DEL on Redis
                    RedisCache.set("grp:a", "1")
                    RedisCache.set("grp:b", "2")
                    RedisCache.delPrefix("grp:")
                    assertNull(RedisCache.get("grp:a"))
                    assertNull(RedisCache.get("grp:b"))
                    assertEquals("stay", RedisCache.get("srv:perm"))

                    // Hot-reload to enable=false switches cleanly to local cache without touching Redis
                    RedisCache.link(redisConfig(enable = false, host = server.host, port = server.port))
                    assertNull(RedisCache.get("srv:perm"))
                    RedisCache.set("local_only", "v1")
                    assertEquals("v1", RedisCache.get("local_only"))
                    assertNull(server.rawGet("local_only"))

                    // Fallback on unreachable port switches to local cache without crashing
                    val unusedPort = ServerSocket(0).use { it.localPort }
                    RedisCache.link(redisConfig(enable = true, host = "127.0.0.1", port = unusedPort))
                    RedisCache.set("fallback_key", "ok")
                    assertEquals("ok", RedisCache.get("fallback_key"))
                }
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `dual plugin contexts isolate RedisCache state and unload cleans up only closing plugin`() {
        EmbeddedRedisServer().use { server ->
            val ctxA = newContext("cache_plugin_a")
            val ctxB = newContext("cache_plugin_b")
            try {
                // Plugin A uses local cache; Plugin B uses Redis
                ScopedContext.runWith(ctxA) {
                    RedisCache.link(redisConfig(enable = false, host = server.host, port = server.port))
                    RedisCache.set("shared", "from-local-A")
                }
                ScopedContext.runWith(ctxB) {
                    RedisCache.link(redisConfig(enable = true, host = server.host, port = server.port))
                    RedisCache.set("shared", "from-redis-B")
                }

                ScopedContext.runWith(ctxA) {
                    assertEquals("from-local-A", RedisCache.get("shared"))
                }
                ScopedContext.runWith(ctxB) {
                    assertEquals("from-redis-B", RedisCache.get("shared"))
                }

                // Unload Plugin A -> clears A's state, B continues reading/writing Redis normally
                ctxA.close()
                ScopedContext.runWith(ctxB) {
                    assertEquals("from-redis-B", RedisCache.get("shared"))
                    RedisCache.set("b_after_a_unload", "alive")
                    assertEquals("alive", RedisCache.get("b_after_a_unload"))
                }

                // Unload Plugin B -> releases B's Redis connection cleanly
                ctxB.close()
            } finally {
                runCatching { ctxA.close() }
                runCatching { ctxB.close() }
            }
        }
    }
}

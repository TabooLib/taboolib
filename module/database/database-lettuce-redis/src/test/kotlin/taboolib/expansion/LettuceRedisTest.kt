package taboolib.expansion

import io.lettuce.core.pubsub.RedisPubSubAdapter
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.expansion.util.createClient
import taboolib.expansion.util.createLettuceRedisConfig
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LettuceRedisTest {

    @TempDir
    lateinit var tempDir: Path

    private fun newContext(id: String): PluginContext {
        val folder = tempDir.resolve("plugins/$id").toFile().apply { mkdirs() }
        val cl = URLClassLoader(emptyArray<URL>(), javaClass.classLoader)
        return PluginContext(id, "1.0.0", folder, File(folder, "$id.jar"), cl, Any())
    }

    private fun lettuceConfig(
        host: String,
        port: Int,
        database: Int = 0,
        password: String? = null,
    ): LettuceRedisConfig {
        val passLine = if (password != null) "password: $password" else ""
        val conf = Configuration.loadFromString(
            """
            host: $host
            port: $port
            $passLine
            ssl: false
            timeout: PT5S
            database: $database
            ioThreadPoolSize: 2
            computationThreadPoolSize: 2
            autoReconnect: false
            pingBeforeActivateConnection: true
            pool:
              maxTotal: 4
              maxIdle: 4
              minIdle: 0
            asyncPool:
              maxTotal: 4
              maxIdle: 4
              minIdle: 0
            """.trimIndent(),
            Type.YAML
        )
        return createLettuceRedisConfig(conf)
    }

    @Test
    fun `sync commands and pubsub work end to end against embedded RESP2 server`() {
        EmbeddedRedisServer(expectedPassword = "let-pass").use { server ->
            val ctx = newContext("lettuce_sync")
            try {
                val client = ScopedContext.callWith(ctx) {
                    lettuceConfig(server.host, server.port, password = "let-pass").createClient().also {
                        it.startSync(autoRelease = true)
                    }
                }

                // Basic KV, TTL, Hash, List, Set commands
                assertEquals("PONG", client.useCommands { it.ping() })
                assertEquals("OK", client.useCommands { it.set("k1", "你好Lettuce") })
                assertEquals("你好Lettuce", client.useCommands { it.get("k1") })
                assertEquals(1L, client.useCommands { it.exists("k1") })

                client.useCommands { it.psetex("k_ttl", 5000L, "temp") }
                assertTrue((client.useCommands { it.pttl("k_ttl") } ?: 0L) > 0L)
                assertEquals(1L, client.useCommands { it.del("k_ttl") })
                assertNull(client.useCommands { it.get("k_ttl") })

                client.useCommands {
                    it.hset("h1", mapOf("a" to "1", "b" to "2"))
                }
                assertEquals("1", client.useCommands { it.hget("h1", "a") })
                assertEquals(mapOf("a" to "1", "b" to "2"), client.useCommands { it.hgetall("h1") })
                assertEquals(1L, client.useCommands { it.hdel("h1", "b") })

                // Pub/Sub
                val received = AtomicReference<Pair<String, String>?>()
                val latch = CountDownLatch(1)
                client.pubSubConnection!!.addListener(object : RedisPubSubAdapter<String, String>() {
                    override fun message(channel: String, message: String) {
                        received.set(channel to message)
                        latch.countDown()
                    }
                })
                client.usePubSubCommands { it.subscribe("lettuce.news") }
                client.useCommands { it.publish("lettuce.news", "broadcast-1") }
                assertTrue(latch.await(3, TimeUnit.SECONDS))
                assertEquals("lettuce.news" to "broadcast-1", received.get())
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `async commands propagate exact PluginContext and survive callback exceptions cleanly`() {
        EmbeddedRedisServer().use { server ->
            val ctxA = newContext("lettuce_async_a")
            val ctxB = newContext("lettuce_async_b")
            try {
                val clientA = ScopedContext.callWith(ctxA) {
                    lettuceConfig(server.host, server.port).createClient().also {
                        it.start(autoRelease = true).get(5, TimeUnit.SECONDS)
                    }
                }
                val clientB = ScopedContext.callWith(ctxB) {
                    lettuceConfig(server.host, server.port).createClient().also {
                        it.start(autoRelease = true).get(5, TimeUnit.SECONDS)
                    }
                }

                val seenCtxA = AtomicReference<PluginContext?>()
                val seenCtxB = AtomicReference<PluginContext?>()
                val seenCtxReactive = AtomicReference<PluginContext?>()

                val futureA = ScopedContext.callWith(ctxA) {
                    clientA.useAsyncCommands { cmd ->
                        seenCtxA.set(ScopedContext.currentOrNull())
                        cmd.set("async:a", "val-a").thenCompose { cmd.get("async:a") }
                    }
                }
                val futureB = ScopedContext.callWith(ctxB) {
                    clientB.useAsyncCommands { cmd ->
                        seenCtxB.set(ScopedContext.currentOrNull())
                        cmd.set("async:b", "val-b").thenCompose { cmd.get("async:b") }
                    }
                }

                assertEquals("val-a", futureA.get(5, TimeUnit.SECONDS)!!.toCompletableFuture().get(5, TimeUnit.SECONDS))
                assertEquals("val-b", futureB.get(5, TimeUnit.SECONDS)!!.toCompletableFuture().get(5, TimeUnit.SECONDS))

                val futureReactive = ScopedContext.callWith(ctxA) {
                    clientA.useReactiveCommands { cmd ->
                        seenCtxReactive.set(ScopedContext.currentOrNull())
                        cmd.get("async:a")
                    }
                }
                assertEquals("val-a", futureReactive.get(5, TimeUnit.SECONDS)!!.block(java.time.Duration.ofSeconds(5)))

                assertSame(ctxA, seenCtxA.get())
                assertSame(ctxB, seenCtxB.get())
                assertSame(ctxA, seenCtxReactive.get())

                // Regression: exception inside async callback logs safely and returns null instead of crashing with MissingPluginContextException
                val failedResult = ScopedContext.callWith(ctxA) {
                    clientA.useAsyncCommands<String> {
                        throw IllegalStateException("simulated callback failure")
                    }
                }.get(5, TimeUnit.SECONDS)
                assertNull(failedResult)
            } finally {
                runCatching { ctxA.close() }
                runCatching { ctxB.close() }
            }
        }
    }

    @Test
    fun `unloading plugin A safely closes its lettuce resources while plugin B remains active`() {
        EmbeddedRedisServer().use { server ->
            val ctxA = newContext("lettuce_unload_a")
            val ctxB = newContext("lettuce_unload_b")
            try {
                val clientA = ScopedContext.callWith(ctxA) {
                    lettuceConfig(server.host, server.port).createClient().also {
                        it.startSync(autoRelease = true)
                    }
                }
                val clientB = ScopedContext.callWith(ctxB) {
                    lettuceConfig(server.host, server.port).createClient().also {
                        it.startSync(autoRelease = true)
                    }
                }

                assertEquals("PONG", clientA.useCommands { it.ping() })
                assertEquals("PONG", clientB.useCommands { it.ping() })

                // Unload plugin A
                ctxA.close()
                assertNull(clientA.pool)
                assertNull(clientA.asyncPool)
                assertNull(clientA.pubSubConnection)
                assertNull(clientA.client)
                assertNull(clientA.resources)

                // Subsequent calls on stopped client return null safely
                assertNull(clientA.useCommands { it.ping() })
                assertNull(clientA.useAsyncCommands { it.ping() }.get(3, TimeUnit.SECONDS))
                assertNull(clientA.usePubSubCommands { it.ping() })
                // Idempotent stop
                assertDoesNotThrow { clientA.stop() }

                // Plugin B continues working normally
                assertNotNull(clientB.client)
                assertEquals("PONG", clientB.useCommands { it.ping() })
                clientB.useCommands { it.set("still_alive", "yes") }
                assertEquals("yes", clientB.useCommands { it.get("still_alive") })

                // Unload plugin B
                ctxB.close()
                assertNull(clientB.client)
                assertNull(clientB.resources)
            } finally {
                runCatching { ctxA.close() }
                runCatching { ctxB.close() }
            }
        }
    }

    @Test
    fun `config validation rejects invalid entries and database index isolates logical dbs`() {
        // Missing host
        val missingHost = Configuration.loadFromString("timeout: PT5S\n", Type.YAML)
        assertThrows(IllegalStateException::class.java) {
            createLettuceRedisConfig(missingHost)
        }

        // Invalid duration format
        val badTimeout = Configuration.loadFromString("host: 127.0.0.1\ntimeout: not-a-duration\n", Type.YAML)
        assertThrows(IllegalStateException::class.java) {
            createLettuceRedisConfig(badTimeout)
        }

        // Logical DB index isolation via SELECT
        EmbeddedRedisServer().use { server ->
            val ctx0 = newContext("lettuce_db0")
            val ctx2 = newContext("lettuce_db2")
            try {
                val c0 = ScopedContext.callWith(ctx0) {
                    lettuceConfig(server.host, server.port, database = 0).createClient().also { it.startSync(true) }
                }
                val c2 = ScopedContext.callWith(ctx2) {
                    lettuceConfig(server.host, server.port, database = 2).createClient().also { it.startSync(true) }
                }
                c0.useCommands { it.set("slot", "in-db-0") }
                c2.useCommands { it.set("slot", "in-db-2") }
                assertEquals("in-db-0", c0.useCommands { it.get("slot") })
                assertEquals("in-db-2", c2.useCommands { it.get("slot") })
            } finally {
                runCatching { ctx0.close() }
                runCatching { ctx2.close() }
            }
        }
    }
}

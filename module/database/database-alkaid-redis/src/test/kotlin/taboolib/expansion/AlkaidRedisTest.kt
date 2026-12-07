package taboolib.expansion

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformServices
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.module.configuration.Configuration
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AlkaidRedisTest {

    @TempDir
    lateinit var tempDir: Path

    private class ManualTask(
        val runnable: PlatformExecutor.PlatformRunnable,
    ) : PlatformExecutor.PlatformTask {
        val cancelled = AtomicBoolean(false)
        override fun cancel() {
            cancelled.set(true)
        }
        fun tick() {
            if (!cancelled.get()) runnable.executor.invoke(this)
        }
    }

    private class ManualExecutor : PlatformExecutor {
        val periodicTasks = CopyOnWriteArrayList<ManualTask>()
        override fun submit(runnable: PlatformExecutor.PlatformRunnable): PlatformExecutor.PlatformTask {
            val task = ManualTask(runnable)
            if (runnable.period > 0) periodicTasks += task else runnable.executor.invoke(task)
            return task
        }
        override fun start() {}
    }

    private fun newContext(id: String): Pair<PluginContext, ManualExecutor> {
        val folder = tempDir.resolve("plugins/$id").toFile().apply { mkdirs() }
        val cl = URLClassLoader(emptyArray<URL>(), javaClass.classLoader)
        val ctx = PluginContext(id, "1.0.0", folder, File(folder, "$id.jar"), cl, Any())
        val exec = ManualExecutor()
        PlatformFactory.bindPlatform(ctx, PlatformServices(executor = exec))
        return ctx to exec
    }

    private fun waitUntil(timeoutMs: Long = 3000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(15)
        }
        assertTrue(predicate(), "Condition was not met within ${timeoutMs}ms")
    }

    @Test
    fun `kv hash list set operations and auth fromConfig work against embedded RESP2 server`() {
        EmbeddedRedisServer(expectedUser = "admin", expectedPassword = "secret").use { server ->
            val (ctx, _) = newContext("alkaid_kv")
            try {
                val conf = Configuration.fromMap(
                    mapOf(
                        "host" to server.host,
                        "port" to server.port,
                        "user" to "admin",
                        "password" to "secret",
                        "connect" to 8,
                        "timeout" to 2000
                    )
                )

                val conn = ScopedContext.callWith(ctx) {
                    AlkaidRedis.create().fromConfig(conf).connect().connection()
                }

                // KV operations including UTF-8
                conn["greeting"] = "你好Redis"
                assertEquals("你好Redis", conn["greeting"])
                assertTrue(conn.contains("greeting"))
                assertEquals("string", conn.type("greeting"))

                // setNx does not overwrite existing key
                conn.setNx("greeting", "overwritten")
                assertEquals("你好Redis", conn["greeting"])
                conn.setNx("fresh", "initial")
                assertEquals("initial", conn["fresh"])

                // setEx & TTL
                conn.setEx("temp", "ephemeral", 1, TimeUnit.SECONDS)
                assertTrue(conn.ttl("temp") in 0..2)
                assertTrue(conn.pttl("temp") > 0)

                // numeric counters
                assertEquals(1L, conn.incr("counter"))
                assertEquals(6L, conn.incrBy("counter", 5))
                assertEquals(5L, conn.decr("counter"))
                assertEquals(2L, conn.decrBy("counter", 3))

                // Hash operations
                assertEquals(1L, conn.hset("profile:1", "name", "Steve"))
                conn.hmset("profile:1", mapOf("level" to "10", "guild" to "Alpha"))
                assertEquals("Steve", conn.hget("profile:1", "name"))
                assertEquals(listOf("Steve", "10", null), conn.hmget("profile:1", "name", "level", "missing"))
                assertTrue(conn.hexists("profile:1", "guild"))
                assertEquals(3L, conn.hlen("profile:1"))
                assertEquals(setOf("name", "level", "guild"), conn.hkeys("profile:1"))
                assertEquals(mapOf("name" to "Steve", "level" to "10", "guild" to "Alpha"), conn.hgetAll("profile:1"))
                assertEquals(15L, conn.hincrBy("profile:1", "level", 5))
                assertEquals(1L, conn.hdel("profile:1", "guild"))
                assertFalse(conn.hexists("profile:1", "guild"))

                // List & Set operations
                conn.rpush("queue", "a", "b")
                conn.lpush("queue", "z")
                assertEquals(listOf("z", "a", "b"), conn.lrange("queue", 0, -1))
                assertEquals("z", conn.lpop("queue"))
                assertEquals("b", conn.rpop("queue"))

                conn.sadd("tags", "pvp", "survival", "pvp")
                assertEquals(2L, conn.scard("tags"))
                assertTrue(conn.sismember("tags", "pvp"))
                assertEquals(setOf("pvp", "survival"), conn.smembers("tags"))

                // delete & keys
                conn.delete("fresh")
                assertFalse(conn.contains("fresh"))
                assertTrue(conn.keys("profile:*").contains("profile:1"))

                conn.close()
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `distributed lock prevents cross-token unlock supports expiry and stops watchdog on unload`() {
        EmbeddedRedisServer().use { server ->
            val (ctx, exec) = newContext("alkaid_lock")
            try {
                val conn = ScopedContext.callWith(ctx) {
                    AlkaidRedis.create().host(server.host).port(server.port).connect().connection()
                }

                val lockA = ScopedContext.callWith(ctx) {
                    conn.getLock("order:42") {
                        internalLockLeaseTime = 10L
                    }
                }
                val lockB = ScopedContext.callWith(ctx) {
                    conn.getLock("order:42") {
                        internalLockLeaseTime = 10L
                    }
                }

                assertTrue(lockA.tryLock())
                // Mutual exclusion: lockB cannot acquire while lockA holds it
                assertFalse(lockB.tryLock())
                // Non-owner cannot unlock lockA (UUID token protection)
                assertThrows(RuntimeException::class.java) {
                    lockB.unlock()
                }
                // Lock key is still held in Redis
                assertTrue(conn.contains(lockA.lockName))

                // Watchdog tick renews lease while held
                assertEquals(1, exec.periodicTasks.size)
                exec.periodicTasks[0].tick()
                assertFalse(exec.periodicTasks[0].cancelled.get())

                // Owner unlocks successfully
                lockA.unlock()
                assertFalse(conn.contains(lockA.lockName))
                // Watchdog self-cancels on next tick after unlock
                exec.periodicTasks[0].tick()
                assertTrue(exec.periodicTasks[0].cancelled.get())

                // Now lockB can acquire with a short 1s lease and expire naturally
                lockB.internalLockLeaseTime = 1L
                assertTrue(lockB.tryLock())
                Thread.sleep(1150)
                assertFalse(conn.contains(lockB.lockName))

                // After expiry, a fresh contender can acquire immediately
                val lockC = ScopedContext.callWith(ctx) { conn.getLock("order:42") }
                assertTrue(lockC.tryLock())

                // Closing PluginContext cancels lockC's watchdog on next tick
                val watchdogC = exec.periodicTasks.last()
                ctx.close()
                watchdogC.tick()
                assertTrue(watchdogC.cancelled.get())
            } finally {
                runCatching { ctx.close() }
            }
        }
    }

    @Test
    fun `pubsub restores exact PluginContext on async callbacks supports patternMode and unsubscribes on close`() {
        EmbeddedRedisServer().use { server ->
            val (ctxHost, _) = newContext("alkaid_host")
            val (ctxA, _) = newContext("alkaid_sub_a")
            val (ctxB, _) = newContext("alkaid_sub_b")
            try {
                // Shared connection owned by host
                val sharedConn = ScopedContext.callWith(ctxHost) {
                    AlkaidRedis.create().host(server.host).port(server.port).connect().connection()
                }

                val latchA = CountDownLatch(1)
                val latchB = CountDownLatch(1)
                val latchPattern = CountDownLatch(1)
                val observedCtxA = AtomicReference<PluginContext?>()
                val observedCtxB = AtomicReference<PluginContext?>()
                val observedCtxPattern = AtomicReference<PluginContext?>()
                val countA = AtomicInteger(0)
                val countB = AtomicInteger(0)
                val receivedPattern = AtomicReference<Pair<String, String>?>()

                ScopedContext.runWith(ctxA) {
                    sharedConn.subscribe("chat.global") {
                        observedCtxA.set(ScopedContext.currentOrNull())
                        countA.incrementAndGet()
                        latchA.countDown()
                    }
                    sharedConn.subscribe("events.*", patternMode = true) {
                        observedCtxPattern.set(ScopedContext.currentOrNull())
                        receivedPattern.set(channel to message)
                        latchPattern.countDown()
                    }
                }

                ScopedContext.runWith(ctxB) {
                    sharedConn.subscribe("chat.global") {
                        observedCtxB.set(ScopedContext.currentOrNull())
                        countB.incrementAndGet()
                        latchB.countDown()
                    }
                }

                // Wait until all 3 subscriptions are registered on server
                waitUntil {
                    server.activeSubscriberCount("chat.global") == 2 &&
                        server.activePatternSubscriberCount("events.*") == 1
                }

                sharedConn.publish("chat.global", "hello-all")
                sharedConn.publish("events.login", "player-steve")

                assertTrue(latchA.await(3, TimeUnit.SECONDS))
                assertTrue(latchB.await(3, TimeUnit.SECONDS))
                assertTrue(latchPattern.await(3, TimeUnit.SECONDS))

                // Async callback thread precisely restored each subscriber's PluginContext
                assertSame(ctxA, observedCtxA.get())
                assertSame(ctxB, observedCtxB.get())
                assertSame(ctxA, observedCtxPattern.get())
                assertEquals("events.login" to "player-steve", receivedPattern.get())

                // Unload plugin A: its exact & pattern subscriptions auto-unsubscribe without leaking
                ctxA.close()
                waitUntil {
                    server.activeSubscriberCount("chat.global") == 1 &&
                        server.activePatternSubscriberCount("events.*") == 0
                }

                // Publish again: only plugin B receives it; plugin A count does not change
                val beforeA = countA.get()
                val beforeB = countB.get()
                sharedConn.publish("chat.global", "after-a-unload")
                waitUntil { countB.get() == beforeB + 1 }
                Thread.sleep(80)
                assertEquals(beforeA, countA.get())

                // Unload plugin B: all subscribers drop to 0
                ctxB.close()
                waitUntil { server.totalActiveSubscribers() == 0 }

                // Unload host: connection closes cleanly and refuses further operations
                ctxHost.close()
                assertThrows(IllegalStateException::class.java) {
                    sharedConn["after_close"]
                }
            } finally {
                runCatching { ctxA.close() }
                runCatching { ctxB.close() }
                runCatching { ctxHost.close() }
            }
        }
    }
}

package taboolib.common.util

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

class PluginSessionTest {

    private val a = PluginContext("a", "1", null, null, null, null)
    private val b = PluginContext("b", "1", null, null, null, null)
    private val map = PluginSessionMap<String, String>()

    @Test
    fun `single value follows the last writer even for the same instance`() {
        var hook: Any? by pluginSession()
        val shared = Any()
        ScopedContext.runWith(a) { repeat(10) { hook = shared } }
        assertEquals(1, a.closeableCount)
        ScopedContext.runWith(b) { hook = shared }
        assertEquals(0, a.closeableCount)
        a.close()
        assertSame(shared, hook)
        b.close()
        assertNull(hook)
    }

    @Test
    fun `changes reflect published state and failed notification does not retain keys`() {
        val changes = mutableListOf<Map<String, String?>>()
        lateinit var handlers: PluginSessionMap<String, String>
        handlers = PluginSessionMap { keys ->
            changes += keys.associateWith { handlers[it] }
            if (keys.size == 2) error("notification failed")
        }
        handlers.put("first", "old", a)
        handlers.put("first", "new", b)
        handlers.put("second", "other", b)
        a.close()
        assertEquals(3, changes.size)
        assertEquals(mapOf("first" to "new"), changes[1])
        assertThrows(IllegalStateException::class.java) { handlers.clear() }
        assertTrue(handlers.isEmpty())
        assertEquals(0, b.closeableCount)
        handlers.put("last", "value", b)
        b.close()
        assertEquals(mapOf("last" to null), changes.last())
    }

    /** 使用同一份编译产物模拟不同插件，避免测试只覆盖共享线程上下文。 */
    class Writer : Runnable {

        lateinit var handlers: PluginSessionMap<String, String>
        lateinit var members: PluginSessionSet<String>
        lateinit var name: String

        override fun run() {
            handlers["shared"] = name
            members += name
        }
    }

    @Test
    fun `plugin class loader wins over host thread even after unload`() {
        val members = PluginSessionSet<String>()
        val type = Writer::class.java
        val bytes = type.getResourceAsStream("/${type.name.replace('.', '/')}.class")!!.use { it.readBytes() }

        // 两份写入代码共享宿主的表，但各自由独立的插件类加载器定义。
        fun plugin(name: String): Pair<PluginContext, Runnable> {
            val loader = object : ClassLoader(type.classLoader) {
                fun loadWriter(): Class<*> = defineClass(type.name, bytes, 0, bytes.size)
            }
            val writer = loader.loadWriter().getDeclaredConstructor().newInstance() as Runnable
            writer.javaClass.getField("handlers").set(writer, map)
            writer.javaClass.getField("members").set(writer, members)
            writer.javaClass.getField("name").set(writer, name)
            return PluginContext(Any(), name, loader) to writer
        }

        val (first, oldWriter) = plugin("first")
        val (second, newWriter) = plugin("second")
        try {
            ScopedContext.runWith(a) {
                oldWriter.run()
                newWriter.run()
                assertEquals(0, a.closeableCount)
                assertEquals(2, second.closeableCount)

                first.close()
                assertEquals(setOf("second"), members)
                assertThrows(IllegalStateException::class.java) { oldWriter.run() }
                assertEquals("second", map["shared"])
                assertEquals(0, a.closeableCount)
            }
        } finally {
            first.close()
            second.close()
            a.close()
            b.close()
        }
        assertTrue(map.isEmpty())
        assertTrue(members.isEmpty())
    }

    /** 模拟宿主声明的 `by pluginSession()` 扩展点，验证跨类加载器写入归属到轻插件而非宿主。 */
    class HostBridge {
        var provider: Any? by pluginSession()
    }

    class BridgeWriter : Runnable {
        lateinit var bridge: HostBridge
        lateinit var label: String

        override fun run() {
            val tag = label
            bridge.provider = object : Any() {
                override fun toString(): String = tag
            }
        }
    }

    @Test
    fun `delegated property binds to writing light plugin rather than declaring host`() {
        fun readBytes(type: Class<*>): ByteArray =
            type.getResourceAsStream("/${type.name.replace('.', '/')}.class")!!.use { it.readBytes() }

        val hostBytes = readBytes(HostBridge::class.java)
        val writerBytes = readBytes(BridgeWriter::class.java)
        val implName = "${BridgeWriter::class.java.name}\$run\$1"
        val implBytes = BridgeWriter::class.java.getResourceAsStream("/${implName.replace('.', '/')}.class")!!.use { it.readBytes() }
        val hostLoader = object : ClassLoader(HostBridge::class.java.classLoader) {
            fun loadHost(): Class<*> = defineClass(HostBridge::class.java.name, hostBytes, 0, hostBytes.size)
        }
        val hostClass = hostLoader.loadHost()
        val hostInstance = hostClass.getDeclaredConstructor().newInstance()
        val getProvider = hostClass.getMethod("getProvider")
        val setProvider = hostClass.getMethod("setProvider", Any::class.java)
        val hostCtx = PluginContext(Any(), "host", hostLoader)

        fun guest(name: String): Pair<PluginContext, Runnable> {
            val loader = object : ClassLoader(hostLoader) {
                override fun loadClass(className: String, resolve: Boolean): Class<*> {
                    if (className == implName) {
                        val loaded = findLoadedClass(className) ?: defineClass(implName, implBytes, 0, implBytes.size)
                        if (resolve) resolveClass(loaded)
                        return loaded
                    }
                    return super.loadClass(className, resolve)
                }

                fun loadGuest(): Class<*> = defineClass(BridgeWriter::class.java.name, writerBytes, 0, writerBytes.size)
            }
            val writer = loader.loadGuest().getDeclaredConstructor().newInstance() as Runnable
            writer.javaClass.getField("bridge").set(writer, hostInstance)
            writer.javaClass.getField("label").set(writer, name)
            return PluginContext(Any(), name, loader) to writer
        }

        val (first, firstWriter) = guest("first")
        val (second, secondWriter) = guest("second")
        try {
            // 即使处于宿主线程上下文，写入轻插件实现对象也必须归属轻插件而非宿主。
            ScopedContext.runWith(hostCtx) {
                firstWriter.run()
                assertEquals("first", getProvider.invoke(hostInstance).toString())
                assertEquals(0, hostCtx.closeableCount)
                assertEquals(1, first.closeableCount)

                // 轻插件卸载后，宿主声明的委托属性自动清空；迟到写入不得回退到宿主。
                first.close()
                assertNull(getProvider.invoke(hostInstance))
                assertThrows(IllegalStateException::class.java) { firstWriter.run() }
                assertNull(getProvider.invoke(hostInstance))
                assertEquals(0, hostCtx.closeableCount)

                // 新轻插件接管后，归属其自身并在卸载时清除。
                secondWriter.run()
                assertEquals("second", getProvider.invoke(hostInstance).toString())
                assertEquals(0, hostCtx.closeableCount)
                assertEquals(1, second.closeableCount)
                second.close()
                assertNull(getProvider.invoke(hostInstance))
            }

            // 轻插件在自身上下文写入 JDK 或宿主类实例时，同样归属轻插件而非宿主。
            val (third, _) = guest("third")
            try {
                ScopedContext.runWith(third) {
                    setProvider.invoke(hostInstance, "jdk-string")
                    assertEquals("jdk-string", getProvider.invoke(hostInstance))
                    assertEquals(0, hostCtx.closeableCount)
                    assertEquals(1, third.closeableCount)

                    setProvider.invoke(hostInstance, hostInstance)
                    assertSame(hostInstance, getProvider.invoke(hostInstance))
                    assertEquals(0, hostCtx.closeableCount)
                    assertEquals(1, third.closeableCount)
                }
                third.close()
                assertNull(getProvider.invoke(hostInstance))
            } finally {
                third.close()
            }
        } finally {
            first.close()
            second.close()
            hostCtx.close()
        }
    }

    @Test
    fun `one node per plugin and last removal detaches immediately`() {
        ScopedContext.runWith(a) {
            repeat(10000) { map["same"] = it.toString() }
            map["extra"] = "keep"
        }
        assertEquals(1, a.closeableCount)
        assertEquals("9999", map.remove("same"))
        assertEquals(1, a.closeableCount)
        assertEquals("keep", map.put("extra", "new", b))
        assertTrue(a.topCloseableSources(5).isEmpty())
        assertEquals(0, a.closeableCount)
        assertEquals(1, b.closeableCount)
        map.clear()
        assertEquals(0, b.closeableCount)
        assertTrue(map.isEmpty())
        a.close()
        b.close()
    }

    @Test
    fun `old unload snapshot cannot remove replacement or retain equal key`() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val freshKey = String("key".toCharArray())
        val freshValue = String("value".toCharArray())
        map.put("key", "value", a)
        map.put("shared", "same", a)
        map.put("drop", "old", a)

        // 关闭按逆序执行。在旧回调已经进入快照、尚未执行时让新插件接管。
        a.registerCloseable {
            entered.countDown()
            check(resume.await(5, SECONDS))
        }
        val closing = CompletableFuture.runAsync { a.close() }
        try {
            assertTrue(entered.await(5, SECONDS))
            map.put(freshKey, freshValue, b)
            map.put("shared", "same", b)
            assertThrows(IllegalStateException::class.java) { map.put("key", "bad", a) }
        } finally {
            resume.countDown()
        }
        closing.get(5, SECONDS)
        assertEquals(0, a.closeReport.failed)
        assertEquals(2, map.size)
        assertSame(freshKey, map.keys.first { it == "key" })
        assertSame(freshValue, map["key"])
        assertEquals("same", map["shared"])
        b.close()
        assertTrue(map.isEmpty())
    }

    @Test
    fun `set duplicates retain first owner and iterators see stable snapshots`() {
        val set = PluginSessionSet<String>()
        ScopedContext.runWith(a) { set += "first" }
        assertFalse(set.add("first", b))
        assertEquals(0, b.closeableCount)
        ScopedContext.runWith(b) { set += "second" }
        val snapshot = set.iterator()
        a.close()
        assertEquals(listOf("first", "second"), snapshot.asSequence().toList())
        assertEquals(setOf("second"), set)
        set -= "second"
        assertEquals(0, b.closeableCount)
        b.close()
    }

    @Test
    fun `missing context never becomes a permanent entry`() {
        assertThrows(IllegalStateException::class.java) { map["key"] = "value" }
        assertTrue(map.isEmpty())
        a.close()
        b.close()
    }

    @Test
    fun `concurrent close and write cannot orphan entries`() {
        repeat(300) {
            val owner = PluginContext("race", "1", null, null, null, null)
            val closing = CompletableFuture.runAsync { owner.close() }
            try {
                map.put("test", "value", owner)
            } catch (failure: IllegalStateException) {
                if (!owner.isClosed) {
                    throw failure
                }
            }
            closing.get(5, SECONDS)
            assertTrue(map.isEmpty())
            assertEquals(0, owner.closeableCount)
            assertEquals(0, owner.closeReport.failed)
        }
        a.close()
        b.close()
    }
}

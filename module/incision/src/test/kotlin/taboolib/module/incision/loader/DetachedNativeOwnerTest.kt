package taboolib.module.incision.loader

import io.izzel.incision.bridge.IncisionBridge
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.net.URLClassLoader

class DetachedNativeOwnerTest {
    @Test
    fun `host has no plugin parent and declares the complete native table`() {
        val host = DetachedNativeOwner.loadHost()
        assertSame(URLClassLoader::class.java, host.classLoader.javaClass)
        assertNull(host.classLoader.parent)
        assertThrows(ClassNotFoundException::class.java) { host.classLoader.loadClass(JvmtiBackend::class.java.name) }
        val table = host.declaredMethods.filter { Modifier.isNative(it.modifiers) }
        assertEquals(16, table.size)
        assertTrue(table.all { Modifier.isStatic(it.modifiers) })
        assertTrue(table.any { it.name == "nLoadedClassCount" })
        assertTrue(table.any { it.name == "nRetransformByName" })
    }

    @Test
    fun `publisher leaves before peer and new lifetime can acquire ownership`() {
        TestOwner.disposals = 0
        repeat(2) { iteration ->
            val host = TestOwner::class.java
            val publisher = Publisher::class.java
            val peer = Peer::class.java
            try {
                assertFalse(IncisionBridge.registerNativeBackend(publisher, false))
                assertTrue(IncisionBridge.registerNativeBackend(host, true))
                IncisionBridge.unregisterNativeBackend(host)
                assertTrue(IncisionBridge.registerNativeBackend(peer, false))
                assertArrayEquals(byteArrayOf(1, 2, 3), IncisionBridge.transformNative(null, "sample/Fixture", byteArrayOf(1)))
                IncisionBridge.unregisterNativeBackend(publisher)
                IncisionBridge.unregisterNativeBackend(publisher)
                assertTrue(IncisionBridge.registerNativeBackend(null, false))
                assertEquals(iteration, TestOwner.disposals)
                assertEquals("probe", IncisionBridge.invokeNative("probe", emptyArray()))
                assertArrayEquals(byteArrayOf(1, 3), IncisionBridge.transformNative(null, "sample/Fixture", byteArrayOf(1)))
                assertThrows(IllegalArgumentException::class.java) { IncisionBridge.invokeNative("dispose", emptyArray()) }
            } finally {
                IncisionBridge.unregisterNativeBackend(host)
                IncisionBridge.unregisterNativeBackend(publisher)
                IncisionBridge.unregisterNativeBackend(peer)
            }
            assertFalse(IncisionBridge.registerNativeBackend(null, false))
            assertEquals(iteration + 1, TestOwner.disposals)
        }
    }

    object TestOwner {
        var disposals = 0
        @JvmStatic fun onSharedClassFileLoad(loader: ClassLoader?, name: String, bytes: ByteArray): ByteArray? = null
        @JvmStatic fun sharedNativeInvoke(operation: String, args: Array<Any?>): Any? {
            if (operation == "dispose") disposals++
            return operation
        }
    }

    object Publisher {
        @JvmStatic fun onSharedClassFileLoad(loader: ClassLoader?, name: String, bytes: ByteArray) = bytes + 2
    }

    object Peer {
        @JvmStatic fun onSharedClassFileLoad(loader: ClassLoader?, name: String, bytes: ByteArray) = bytes + 3
    }
}

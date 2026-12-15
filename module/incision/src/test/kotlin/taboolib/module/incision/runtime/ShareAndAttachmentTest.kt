package taboolib.module.incision.runtime

import io.izzel.incision.bridge.IncisionBridge
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.tabooproject.reflex.ReflexClass
import taboolib.module.incision.annotation.Lead
import taboolib.module.incision.annotation.Share
import taboolib.module.incision.annotation.Surgeon
import taboolib.module.incision.annotation.Trail
import taboolib.module.incision.api.Incision
import taboolib.module.incision.api.ShareRef
import taboolib.module.incision.api.Theatre
import taboolib.module.incision.loader.SurgeonScanner
import taboolib.module.incision.remap.NoopResolver
import taboolib.module.incision.weaver.Scalpel
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val SHARE_CLASS = "taboolib.module.incision.runtime.InvocationFixture"

class InvocationFixture {
    fun invoke(depth: Int): Int {
        if (depth < 0) return depth.toString().substring(30).length
        return if (depth == 0) 0 else invoke(depth - 1) + 1
    }
}

class ShareAndAttachmentTest {
    @Surgeon
    object Observer {
        val seen = mutableListOf<Int?>()
        @Lead(scope = "$SHARE_CLASS#invoke(int)int")
        fun before(ctx: Theatre, @Share("depth") depth: ShareRef<Int>) {
            seen += depth.value
            depth.value = ctx.arg(0)
        }

        @Trail(scope = "$SHARE_CLASS#invoke(int)int")
        fun after(ctx: Theatre, @Share("depth") depth: ShareRef<Int>) {
            if (ctx.throwable == null) seen += depth.value
        }
    }

    @AfterEach fun cleanup() {
        Observer.seen.clear()
        TheatreDispatcher.clear()
        IncisionBridge.unregisterLocalDispatcher(javaClass.classLoader)
    }

    @Test fun `actual woven lead and trail share one slot per recursive call and unwind implicit exceptions`() {
        CanonicalBridge.bind(IncisionBridge::class.java)
        IncisionBridge.registerLocalDispatcher(TheatreDispatcher::class.java)
        val holder = ReflexClass.of(Observer::class.java)
        val entries = listOf("before", "after").map { name ->
            val method = holder.structure.methods.single { it.name == name }
            SurgeonScanner().buildEntries(name, 0, true, holder, Observer, method).single()
        }
        entries.forEach { assertTrue(it.sharesInvocation); TheatreDispatcher.register(it) }
        val target = entries.first().target
        val plan = Scalpel.AdviceTargetSpec(target, entries.map { it.kind }.toSet()).also { it.sharesInvocation = true }
        val weaver = Scalpel(NoopResolver, mapOf(target.owner to listOf(plan)))
        val bytes = InvocationFixture::class.java.getResourceAsStream("/${target.owner}.class")!!.use { it.readBytes() }
        val transformed = weaver.weave(weaver.weave(bytes))
        val type = object : ClassLoader(javaClass.classLoader) {
            fun define() = defineClass(SHARE_CLASS, transformed, 0, transformed.size)
        }.define()
        val instance = type.getConstructor().newInstance()
        val call = type.getMethod("invoke", Integer.TYPE)
        assertEquals(2, call.invoke(instance, 2))
        assertEquals(listOf(null, null, null, 0, 1, 2), Observer.seen)
        assertNull(IncisionBridge.currentShare(target.signature))
        val error = assertThrows(InvocationTargetException::class.java) { call.invoke(instance, -1) }
        assertTrue(error.cause is IndexOutOfBoundsException)
        assertNull(IncisionBridge.currentShare(target.signature))
    }

    @Test fun `slots are scoped to plugin invocation and thread and cannot escape`() {
        val first = object : ClassLoader() {}
        val second = object : ClassLoader() {}
        val frame = ShareRuntime.frame("test.scope()V")
        val ref = ShareRuntime.withFrame(frame, first) {
            val mine = Incision.share<Int>("name")
            mine.value = 42
            Incision.share<String>("name", "public").value = "visible"
            ShareRuntime.withFrame(frame, second) {
                assertNull(Incision.share<Int>("name").value)
                assertEquals("visible", Incision.share<String>("name", "public").value)
            }
            assertEquals(42, mine.value)
            mine
        }
        assertThrows(IllegalStateException::class.java) { ref.value }
        assertThrows(IllegalStateException::class.java) { Incision.share<Int>("name") }
        val workers = Executors.newFixedThreadPool(4)
        try {
            (0..63).map { n -> workers.submit<Int> {
                ShareRuntime.withFrame(ShareRuntime.frame("test.scope()V"), first) {
                    val slot = Incision.share<Int>("name")
                    check(slot.value == null)
                    slot.value = n
                    slot.value!!
                }
            } }.forEachIndexed { n, task -> assertEquals(n, task.get(5, TimeUnit.SECONDS)) }
        } finally { workers.shutdownNow() }
    }

    @Test fun `isolated runtimes exchange only explicit namespaced slots through canonical bridge`() {
        val main = TheatreDispatcher::class.java.protectionDomain.codeSource.location
        val tests = SharePeer::class.java.protectionDomain.codeSource.location
        fun isolated() = object : URLClassLoader(arrayOf(main, tests), javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (!name.startsWith("taboolib.module.incision.")) return super.loadClass(name, resolve)
                synchronized(getClassLoadingLock(name)) {
                    val type = findLoadedClass(name) ?: findClass(name)
                    if (resolve) resolveClass(type)
                    return type
                }
            }
        }
        val trace = mutableListOf<Int?>()
        val loaders = listOf(isolated(), isolated())
        try {
            loaders.forEachIndexed { index, loader ->
                loader.loadClass(SharePeer::class.java.name).getMethod("install", Integer.TYPE, List::class.java)
                    .invoke(null, index, trace)
            }
            IncisionBridge.dispatch(javaClass, "sample/Code.check()V@LEAD", null, emptyArray())
            assertEquals(listOf(null, null, null, 1), trace)
        } finally {
            loaders.forEach { IncisionBridge.unregisterLocalDispatcher(it); it.close() }
        }
    }

    @Test fun `attachments use identity initialize once and close only the retiring loader`() {
        val first = object : ClassLoader() {}
        val second = object : ClassLoader() {}
        val calls = AtomicInteger()
        val a = Incision.attachment<String, Int>(first) { calls.incrementAndGet() }
        val b = Incision.attachment<String, Int>(second) { 99 }
        val key = String(charArrayOf('x'))
        val equalKey = String(charArrayOf('x'))
        val workers = Executors.newFixedThreadPool(4)
        try {
            (0..63).map { workers.submit<Int> { a[key] } }.forEach { assertEquals(1, it.get(5, TimeUnit.SECONDS)) }
        } finally { workers.shutdownNow() }
        assertEquals(2, a[equalKey])
        assertEquals(2, a.size)
        assertEquals(1, a.remove(key))
        assertEquals(99, b[key])
        TheatreDispatcher.unregisterByClassLoader(first)
        assertEquals(0, a.size)
        assertThrows(IllegalStateException::class.java) { a[key] }
        assertEquals(99, b[key])
        b.close()
        assertEquals(0, b.size)
    }

    @Test fun `attachment does not retain a discarded receiver`() {
        val field = Incision.attachment<Any, Int> { 7 }
        fun attachTemporary(): WeakReference<Any> {
            val receiver = Any()
            assertEquals(7, field[receiver])
            return WeakReference(receiver)
        }
        try {
            val receiver = attachTemporary()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (field.size > 0 && System.nanoTime() < deadline) {
                System.gc()
                Thread.yield()
            }
            assertNull(receiver.get())
            assertEquals(0, field.size)
        } finally { field.close() }
    }
}

object SharePeer {
    @JvmStatic fun install(index: Int, trace: MutableList<Int?>) {
        val target = taboolib.module.incision.api.MethodCoordinate("sample/Code", "check", "()V")
        val dispatcher = TheatreDispatcher::class.java
        IncisionBridge.registerLocalDispatcher(dispatcher)
        IncisionBridge.registerLocalTarget(dispatcher, target.signature)
        TheatreDispatcher.register(AdviceEntry("x", AdviceKind.LEAD, target, -index, {
            val local = Incision.share<Int>("slot")
            val shared = Incision.share<Int>("slot", "example")
            trace += local.value
            trace += shared.value
            shared.value = index + 1
            local.value = index + 1
            null
        }, classLoader = WeakReference(dispatcher.classLoader)).also { it.sharesInvocation = true })
    }
}

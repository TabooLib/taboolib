package taboolib.module.incision.runtime

import io.izzel.incision.bridge.IncisionBridge
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.dsl.Scalpel
import taboolib.module.incision.loader.Backend
import taboolib.module.incision.command.IncisionCommandHandler
import taboolib.module.incision.remap.NoopResolver
import java.net.URLClassLoader
import java.util.concurrent.atomic.AtomicInteger
import taboolib.module.incision.weaver.Scalpel as Weaver

class SharedContinuationTest {
    private val target = MethodCoordinate("fixtures/Shared", "apply", "()Ljava/lang/Object;")

    @Test
    fun `three dispatcher loaders share one cursor and release independently`() {
        val sequence = mutableListOf<String>()
        val main = TheatreDispatcher::class.java.protectionDomain.codeSource.location
        val tests = IsolatedAdvice::class.java.protectionDomain.codeSource.location
        val loaders = List(3) {
            object : URLClassLoader(arrayOf(main, tests), javaClass.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (!name.startsWith("taboolib.module.incision.")) return super.loadClass(name, resolve)
                    synchronized(getClassLoadingLock(name)) {
                        val type = findLoadedClass(name) ?: findClass(name)
                        if (resolve) resolveClass(type)
                        return type
                    }
                }
            }
        }
        val before = IncisionBridge.pluginLeaseCount()
        try {
            loaders.forEachIndexed { index, loader ->
                val install = loader.loadClass(IsolatedAdvice::class.java.name).getMethod("install", Int::class.javaPrimitiveType, List::class.java)
                install.invoke(null, index, sequence)
                IncisionBridge.setPluginLease(loader, true)
                IncisionBridge.setPluginLease(loader, true)
            }
            assertEquals(before + 3, IncisionBridge.pluginLeaseCount())
            fun run() = IncisionBridge.dispatchOutcome(javaClass, target.signature + "@SPLICE", null, emptyArray()).single()
            assertEquals("done", run())
            assertEquals(listOf("+1", "+0", "+2", "body", "-2", "-0", "-1"), sequence)
            sequence.clear()
            IncisionBridge.unregisterLocalDispatcher(loaders[0])
            IncisionBridge.setPluginLease(loaders[0], false)
            assertEquals(before + 2, IncisionBridge.pluginLeaseCount())
            assertEquals("done", run())
            assertEquals(listOf("+1", "+2", "body", "-2", "-1"), sequence)
        } finally {
            loaders.forEach { IncisionBridge.unregisterLocalDispatcher(it); IncisionBridge.setPluginLease(it, false); it.close() }
        }
        assertEquals(before, IncisionBridge.pluginLeaseCount())
    }

    @Test
    fun `reject ordering cycle before publication and retain old registration`() {
        val chain = AdviceChain(target)
        val a = AdviceEntry("a", AdviceKind.SPLICE, target, 1, { null })
        val b = a.copy(id = "b")
        AdviceOrdering.declare(a, setOf("b"), emptySet())
        AdviceOrdering.declare(b, setOf("a"), emptySet())
        chain.add(a)
        assertThrows(IllegalArgumentException::class.java) { chain.add(b) }
        assertSame(a, chain.list().single())
        assertTrue(Scalpel.sameStructure(listOf(a), listOf(a, b)))
        assertFalse(Scalpel.sameStructure(listOf(a), listOf(a, b.copy(kind = AdviceKind.LEAD))))
        val replacement = a.copy(priority = 9)
        chain.add(replacement)
        assertFalse(chain.removeExact(a))
        assertSame(replacement, chain.list().single())
    }

    @Test
    fun `failed second owner restores first and drops all candidate routes`() {
        val installs = mutableListOf<String>()
        val removals = mutableListOf<String>()
        val backend = object : Backend {
            override val name = "controlled"
            override fun available() = true
            override fun isClassLoaded(className: String) = false
            override fun addTransformer(className: String, transformer: (ByteArray) -> ByteArray?): Backend.BackendToken {
                installs += className
                check(className != "fixtures/Rejected") { "injected failure" }
                return object : Backend.BackendToken { override fun remove() { removals += className } }
            }
        }
        val entry = AdviceEntry("one", AdviceKind.LEAD, target, 1, { null })
        val rejected = entry.copy(id = "two", target = target.copy(owner = "fixtures/Rejected"))
        val failure = assertThrows(IllegalStateException::class.java) {
            Scalpel.installChecked(listOf(entry, rejected), backend)
        }
        assertEquals("injected failure", failure.message)
        assertEquals(listOf(target.owner, rejected.target.owner), installs)
        assertEquals(listOf(target.owner), removals)
        assertTrue(IncisionCommandHandler.inspect(target).contains("entries=0"))
        assertNull(TheatreDispatcher.findChain(target))
    }

    @Test
    fun `woven nullable result or thrown body never falls through a second time`() {
        val type = NullableSubject::class.java
        val owner = type.name.replace('.', '/')
        val coord = MethodCoordinate(owner, "value", "(Ljava/util/concurrent/atomic/AtomicInteger;Z)Ljava/lang/Object;")
        val loader = object : ClassLoader(type.classLoader) {
            fun define(bytes: ByteArray) = defineClass(type.name, bytes, 0, bytes.size)
        }
        val dispatcher = TheatreDispatcher::class.java
        IncisionBridge.registerLocalTarget(dispatcher, coord.signature)
        val entry = AdviceEntry("nullable", AdviceKind.SPLICE, coord, 1, { it.resume.proceed() })
        TheatreDispatcher.register(entry)
        Weaver.currentTransformLoader.set(loader)
        try {
            val weaver = Weaver(NoopResolver, mapOf(owner to listOf(Weaver.AdviceTargetSpec(coord, setOf(AdviceKind.SPLICE)))))
            val transformed = loader.define(weaver.weave(type.getResourceAsStream("/$owner.class")!!.use { it.readBytes() }))
            val method = transformed.getMethod("value", AtomicInteger::class.java, Boolean::class.javaPrimitiveType)
            val counter = AtomicInteger()
            val instance = transformed.getConstructor().newInstance()
            assertNotNull(TheatreDispatcher.resolveBodyInvoker(coord.signature, loader))
            assertNull(method.invoke(instance, counter, false))
            assertEquals(1, counter.get())
            val failure = assertThrows(java.lang.reflect.InvocationTargetException::class.java) { method.invoke(instance, counter, true) }
            assertEquals("expected", failure.cause?.message)
            assertEquals(2, counter.get())
        } finally {
            Weaver.currentTransformLoader.remove()
            TheatreDispatcher.unregister(entry)
            IncisionBridge.unregisterLocalTarget(dispatcher.classLoader, coord.signature)
            BodiesBindings.removeLoader(loader)
        }
    }
}

class NullableSubject {
    fun value(count: AtomicInteger, fail: Boolean): Any? {
        count.incrementAndGet()
        if (fail) error("expected")
        return null
    }
}

object IsolatedAdvice {
    @JvmStatic fun install(index: Int, trace: MutableList<String>) {
        val dispatcher = TheatreDispatcher::class.java
        val target = MethodCoordinate("fixtures/Shared", "apply", "()Ljava/lang/Object;")
        IncisionBridge.registerLocalDispatcher(dispatcher)
        IncisionBridge.registerLocalTarget(dispatcher, target.signature)
        TheatreDispatcher.register(AdviceEntry("shared", AdviceKind.SPLICE, target, listOf(20, 30, 10)[index], {
            trace += "+$index"
            val result = it.resume.proceed()
            trace += "-$index"
            result
        }, pluginName = "P$index"))
        if (index == 2) TheatreDispatcher.register(AdviceEntry("leaf", AdviceKind.SPLICE, target, 0, {
            trace += "body"
            it.resume.proceedResult("done")
        }))
    }
}

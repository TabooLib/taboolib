package taboolib.module.incision.runtime

import io.izzel.incision.bridge.IncisionBridge
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import taboolib.module.incision.dsl.ScalpelBuilder
import taboolib.module.incision.dsl.materialize
import taboolib.module.incision.loader.Backend
import taboolib.module.incision.operation.InvokeSite
import taboolib.module.incision.operation.modifyExpressionValue
import taboolib.module.incision.weaver.Scalpel
import java.net.URLClassLoader
import java.util.function.Function

class GlobalPlanIntegrationTest {
    class Subject { fun max(a: Long, b: Long) = java.lang.Math.max(a, b) }

    @Test
    fun `separate runtime transformers share one physical site and hand off on disable`() {
        val name = Subject::class.java.name
        val owner = name.replace('.', '/')
        val source = javaClass.getResourceAsStream("/$owner.class")!!.use { it.readBytes() }
        val urls = arrayOf(TheatreDispatcher::class.java, PlanParticipant::class.java).map { it.protectionDomain.codeSource.location }.toTypedArray()
        val loaders = List(3) {
            object : URLClassLoader(urls, javaClass.classLoader) {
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
        val participants = loaders.map { it.loadClass(PlanParticipant::class.java.name) }
        val hooks = linkedMapOf<Int, Function<ByteArray, ByteArray>>()
        fun run(expected: Long) {
            var changed = 0
            val output = hooks.values.fold(source) { bytes, hook -> hook.apply(bytes).also { if (it !== bytes) changed++ } }
            assertEquals(1, changed)
            val subject = object : ClassLoader(javaClass.classLoader) {
                fun load() = defineClass(name, output, 0, output.size)
            }.load()
            val value = subject.getMethod("max", Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            assertEquals(expected, value.invoke(subject.getConstructor().newInstance(), 3L, 7L))
        }
        try {
            for ((i, participant) in participants.withIndex()) {
                participant.getMethod("install", String::class.java, Int::class.javaPrimitiveType, MutableMap::class.java)
                    .invoke(null, owner, i, hooks)
            }
            run(7123L)
            participants[0].getMethod("close").invoke(null)
            run(712L)
            participants[2].getMethod("close").invoke(null)
            run(71L)
        } finally {
            participants.forEach { it.getMethod("close").invoke(null) }
            loaders.forEach { it.close() }
        }
        assertTrue(hooks.isEmpty())
        assertFalse(IncisionBridge.sharedPlansV1().containsKey(owner))
    }
}

object PlanParticipant {
    private var token: Backend.BackendToken? = null
    @JvmStatic fun install(owner: String, i: Int, hooks: MutableMap<Int, Function<ByteArray, ByteArray>>) {
        CanonicalBridge.bind(IncisionBridge::class.java)
        val backend = object : Backend {
            override val name = "isolated"
            override fun available() = true
            override fun isClassLoaded(className: String) = false
            override fun addTransformer(className: String, transformer: (ByteArray) -> ByteArray?): Backend.BackendToken {
                hooks[i] = Function { bytes -> transformer(bytes)!! }
                return object : Backend.BackendToken { override fun remove() { hooks.remove(i) } }
            }
        }
        val entry = ScalpelBuilder().apply {
            modifyExpressionValue<Long>("$owner#max(long,long)long", InvokeSite("java.lang.Math#max(long,long)long")) {
                it * 10 + listOf(3, 1, 2)[i]
            }
        }.materialize("participant-$i", this).second.single().copy(priority = listOf(30, 10, 20)[i])
        TheatreDispatcher.register(entry)
        val spec = Scalpel.AdviceTargetSpec(entry.target, setOf(entry.kind), listOf(entry.siteSpec!!))
        token = SharedWeavePlan.install(owner, listOf(spec), listOf(entry), backend).token!!
    }

    @JvmStatic fun close() {
        token?.remove()
        token = null
        TheatreDispatcher.clear()
        IncisionBridge.unregisterLocalDispatcher(javaClass.classLoader)
    }
}

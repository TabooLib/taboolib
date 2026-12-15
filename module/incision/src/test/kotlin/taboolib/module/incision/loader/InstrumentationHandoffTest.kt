package taboolib.module.incision.loader

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.lang.instrument.ClassFileTransformer
import java.lang.instrument.Instrumentation
import java.lang.reflect.Proxy
import java.net.URLClassLoader

class InstrumentationHandoffTest {
    @Test
    fun `all defining loaders are retransformed and transformer is detached once`() {
        val source = InstrumentationBackend::class.java.protectionDomain.codeSource.location
        val name = InstrumentationBackend::class.java.name
        // Isolate both Kotlin singleton and generated callback, leaving the live JVM agent alone.
        val isolated = object : URLClassLoader(arrayOf(source), javaClass.classLoader) {
            override fun loadClass(className: String, resolve: Boolean): Class<*> {
                if (!className.startsWith(name)) return super.loadClass(className, resolve)
                synchronized(getClassLoadingLock(className)) {
                    val loaded = findLoadedClass(className) ?: findClass(className)
                    if (resolve) resolveClass(loaded)
                    return loaded
                }
            }
        }
        isolated.use {
            val type = it.loadClass(name)
            val backend = type.getField("INSTANCE").get(null) as Backend
            val expected = listOf(type, InstrumentationBackend::class.java)
            var installed: ClassFileTransformer? = null
            val batches = mutableListOf<List<*>>()
            val removals = mutableListOf<Any?>()
            val instrumentation = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Instrumentation::class.java)) { _, method, args ->
                when (method.name) {
                    "addTransformer" -> { installed = args[0] as ClassFileTransformer; null }
                    "removeTransformer" -> { removals.add(args[0]); true }
                    "isModifiableClass", "isRetransformClassesSupported" -> true
                    "getAllLoadedClasses" -> expected.toTypedArray()
                    "retransformClasses" -> { batches.add((args[0] as Array<*>).toList()); null }
                    else -> error("unexpected ${method.name}")
                }
            } as Instrumentation
            val callback = type.getDeclaredMethod("register", Instrumentation::class.java).apply { isAccessible = true }
                .invoke(backend, instrumentation)
            assertSame(installed, callback)
            type.getDeclaredField("inst").apply { isAccessible = true }.set(null, instrumentation)
            type.getDeclaredField("installed").apply { isAccessible = true }.set(null, installed)
            assertTrue(backend.retransform(name.replace('.', '/')))
            assertEquals(expected, batches.single())
            repeat(2) { type.getMethod("clearTransformers").invoke(backend) }
            assertSame(callback, removals.single())
        }
    }
}

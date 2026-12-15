package taboolib.module.incision.pred

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PredicateLoaderTest {

    @Test
    fun `this resolves the declaring plugin type even on another plugin thread`() {
        val name = PredicateLoaderFixture::class.java.name
        val bytes = javaClass.getResourceAsStream("/${name.replace('.', '/')}.class")!!.use { it.readBytes() }
        fun isolatedType() = object : ClassLoader(PredicateLoaderTest::class.java.classLoader) {
            fun define() = defineClass(name, bytes, 0, bytes.size)
        }.define()

        val first = isolatedType()
        val second = isolatedType()
        val a = PredCompiler.compile("this is $name", AdviceCtx("first", first.classLoader))
        val b = PredCompiler.compile("this is $name", AdviceCtx("second", second.classLoader))
        val ctxA = Context(first.getDeclaredConstructor().newInstance())
        val ctxB = Context(second.getDeclaredConstructor().newInstance())
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        try {
            thread.contextClassLoader = second.classLoader
            assertTrue(a.test(ctxA))
            assertFalse(a.test(ctxB))
            assertTrue(b.test(ctxB))
            assertFalse(b.test(ctxA))
        } finally {
            thread.contextClassLoader = previous
        }
    }

    private class Context(private val self: Any) : EvalContext {
        override fun thisRef() = self
        override fun argAt(i: Int): Any? = error("no arguments")
        override fun argCount() = 0
        override fun result() = null
        override fun env() = emptyMap<String, Any?>()
        override fun site() = null
        override fun caller() = null
    }
}

class PredicateLoaderFixture

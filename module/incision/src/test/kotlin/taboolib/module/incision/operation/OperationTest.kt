package taboolib.module.incision.operation

import io.izzel.incision.bridge.IncisionBridge
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.Type
import org.tabooproject.reflex.ReflexClass
import taboolib.module.incision.annotation.AdviceOrder
import taboolib.module.incision.annotation.Lead
import taboolib.module.incision.api.Theatre
import taboolib.module.incision.annotation.ModifyArg
import taboolib.module.incision.annotation.ModifyArgs
import taboolib.module.incision.annotation.ModifyExpressionValue
import taboolib.module.incision.annotation.ModifyReturnValue
import taboolib.module.incision.annotation.Surgeon
import taboolib.module.incision.annotation.WrapOperation
import taboolib.module.incision.annotation.WrapWithCondition
import taboolib.module.incision.api.Anchor
import taboolib.module.incision.loader.SurgeonScanner
import taboolib.module.incision.runtime.AdviceEntry
import taboolib.module.incision.dsl.ScalpelBuilder
import taboolib.module.incision.dsl.materialize
import taboolib.module.incision.remap.NoopResolver
import taboolib.module.incision.runtime.TheatreDispatcher
import taboolib.module.incision.weaver.Scalpel
import java.lang.reflect.InvocationTargetException

class OperationTest {
    object Shared {
        @JvmField var score: Long = 1L
    }

    class Fixture {
        fun wide(a: Long, b: Long): Long = 10L + java.lang.Math.max(a, b)
        fun text(s: String): String? = s.substring(1)
        fun increment(counter: java.util.concurrent.atomic.AtomicInteger): Int = counter.incrementAndGet()
        fun sink(action: Runnable) = action.run()
        @JvmField var score: Long = 1L
        fun assign(n: Long): Long { score = n; return score }
        fun allocate(n: Int) = StringBuilder(n)
        fun complex(n: Int) = StringBuilder(n + 1)
        fun staticAssign(n: Long): Long { Shared.score = n; return Shared.score }
    }

    @Surgeon
    object Patches {
        private const val fixture = "taboolib.module.incision.operation.OperationTest\$Fixture"
        private const val target = "$fixture#wide(long,long)long"
        private const val fieldTarget = "$fixture#assign(long)long"

        @ModifyArg(target, 0) fun arg(a: Long) = a + 1
        @Lead(scope = target)
        @AdviceOrder("legacy", after = ["other:observer"])
        fun oldLead(theatre: Theatre) { check(theatre.target.name == "wide") }
        @ModifyArgs(target) fun args(a: Array<Any?>) { a[1] = 4L }
        @ModifyReturnValue(target) fun result(value: Long) = value * 2
        @AdviceOrder("wrapper", before = ["other:observer"])
        @WrapOperation(target) fun wrapper(op: Operation<Long>) = op.call() + 3L
        @ModifyExpressionValue(fieldTarget, "$fixture#score:long", Anchor.FIELD_GET)
        fun field(value: Long) = value + 5
        @WrapWithCondition(fieldTarget, "$fixture#score:long", Anchor.FIELD_PUT)
        fun condition(args: Array<Any?>) = (args[0] as Long) > 0
    }

    private val owner = Type.getInternalName(Fixture::class.java)
    private val host = "$owner#wide(long,long)long"
    private val max = InvokeSite("java.lang.Math#max(long,long)long")

    @AfterEach
    fun clear() {
        TheatreDispatcher.clear()
        IncisionBridge.unregisterLocalDispatcher(TheatreDispatcher::class.java.classLoader)
    }

    @Test
    fun `method operations compose with legacy splice and call the original once`() {
        var calls = 0
        val entries = ScalpelBuilder().apply {
            modifyArg<Long>(host, 0) { it + 1 }
            modifyArgs(host) { it[1] = 4L }
            splice(host) { (it.resume.proceed() as Long) + 10 }
            modifyReturnValue<Long>(host) { it * 2 }
        }.materialize("method", this).second
        entries.forEach { TheatreDispatcher.register(it) }
        val result = TheatreDispatcher.dispatch("$owner.wide(JJ)J@SPLICE", Fixture(), arrayOf(2L, 3L)) {
            calls++
            (it[0] as Long) + (it[1] as Long)
        }
        assertEquals(24L, result)
        assertEquals(1, calls)
    }

    @Test
    fun `null passes to outer operation and continuation expires`() {
        val target = "$owner#text(java.lang.String)java.lang.String"
        var saved: Operation<String?>? = null
        val entries = ScalpelBuilder().apply {
            modifyReturnValue<String?>(target) { it ?: "outer" }
            wrapOperation<String?>(target) { saved = it; null }
        }.materialize("method", this).second
        entries.forEach { TheatreDispatcher.register(it) }
        assertEquals("outer", TheatreDispatcher.dispatch(entries.first().target.signature + "@SPLICE", Fixture(), arrayOf("abc")) { error("unexpected") })
        assertThrows(IllegalStateException::class.java) { saved!!.call() }
    }

    private fun woven(block: ScalpelBuilder.() -> Unit) = woven(ScalpelBuilder().apply(block).materialize("fixture", this).second)

    private fun scanned(vararg names: String): List<AdviceEntry> {
        val clazz = ReflexClass.of(Patches::class.java)
        return names.map { name ->
            val method = clazz.structure.methods.single { it.name == name }
            SurgeonScanner().buildEntries(name, 0, true, clazz, Patches, method).single()
        }
    }

    private fun woven(entries: List<AdviceEntry>): Any {
        IncisionBridge.registerLocalDispatcher(TheatreDispatcher::class.java)
        entries.forEach { TheatreDispatcher.register(it) }
        val spec = Scalpel.AdviceTargetSpec(entries.first().target, entries.map { it.kind }.toSet(), entries.map { it.siteSpec!! })
        val original = javaClass.getResourceAsStream("/$owner.class")!!.use { it.readBytes() }
        val bytes = Scalpel(resolver = NoopResolver, targetsByOwner = mapOf(owner to listOf(spec))).weave(original)
        assertTrue(!bytes.contentEquals(original))
        val loader = object : ClassLoader(javaClass.classLoader) {
            fun define() = defineClass(owner.replace('/', '.'), bytes, 0, bytes.size)
        }
        return loader.define().getConstructor().newInstance()
    }

    @Test
    fun `scanner lowers operation annotations into real method chain`() {
        val entries = scanned("arg", "args", "result", "wrapper")
        assertTrue(entries.last().id.endsWith(":wrapper"))
        assertEquals(setOf("other:observer"), entries.last().ordering?.before)
        entries.forEach { TheatreDispatcher.register(it) }
        val result = TheatreDispatcher.dispatch("$owner.wide(JJ)J@SPLICE", Fixture(), arrayOf(1L, 3L)) {
            (it[0] as Long) + (it[1] as Long)
        }
        assertEquals(18L, result)
    }

    @Test
    fun `old lead annotation participates in optional ordering`() {
        val legacy = scanned("oldLead").single()
        assertTrue(legacy.id.endsWith(":legacy"))
        assertEquals(setOf("other:observer"), legacy.ordering?.after)
        assertEquals("annotation", legacy.sourceKind)
    }

    @Test
    fun `static field operations transform write input and read result`() {
        val target = "$owner#staticAssign(long)long"
        val field = "${Shared::class.java.name}#score:long"
        val fixture = woven {
            modifyArg<Long>(target, 0, InvokeSite.fieldPut(field)) { it + 2 }
            modifyExpressionValue<Long>(target, InvokeSite.fieldGet(field)) { it * 3 }
        }
        assertEquals(18L, fixture.javaClass.getMethod("staticAssign", Long::class.javaPrimitiveType).invoke(fixture, 4L))
        assertEquals(6L, Shared.score)
    }

    @Test
    fun `void condition skips original and rejects nonvoid operations`() {
        val fixture = woven {
            wrapWithCondition("$owner#sink(java.lang.Runnable)void", InvokeSite("java.lang.Runnable#run()void")) { false }
        }
        fixture.javaClass.getMethod("sink", Runnable::class.java).invoke(fixture, Runnable { error("not expected") })
        assertThrows(IllegalArgumentException::class.java) { ScalpelBuilder().wrapWithCondition(host, max) { false } }
    }

    @Test
    fun `scanner condition omits a field write and wraps a wide read`() {
        val fixture = woven(scanned("condition", "field"))
        val method = fixture.javaClass.getMethod("assign", Long::class.javaPrimitiveType)
        assertEquals(12L, method.invoke(fixture, 7L))
        assertEquals(12L, method.invoke(fixture, -1L))
        assertEquals(7L, fixture.javaClass.getField("score").getLong(fixture))
    }

    @Test
    fun `straight constructor arguments and original fallback are verifier safe`() {
        val fixture = woven {
            modifyArg<Int>("$owner#allocate(int)java.lang.StringBuilder", 0,
                InvokeSite.constructor("java.lang.StringBuilder#<init>(int)void")) { it + 2 }
        }
        val method = fixture.javaClass.getMethod("allocate", Int::class.javaPrimitiveType)
        assertEquals(9, (method.invoke(fixture, 7) as StringBuilder).capacity())
        TheatreDispatcher.clear()
        assertEquals(7, (method.invoke(fixture, 7) as StringBuilder).capacity())
    }

    @Test
    fun `reject computed constructor arguments rather than exposing uninitialized objects`() {
        assertThrows(taboolib.module.incision.diagnostic.Trauma.Weaving.AsmVerifyError::class.java) {
            woven {
                modifyArg<Int>("$owner#complex(int)java.lang.StringBuilder", 0,
                    InvokeSite.constructor("java.lang.StringBuilder#<init>(int)void")) { it + 2 }
            }
        }
    }

    @Test
    fun `same invocation uses one continuation chain with disabled nodes and one physical call`() {
        val target = "$owner#increment(java.util.concurrent.atomic.AtomicInteger)int"
        val at = InvokeSite("java.util.concurrent.atomic.AtomicInteger#incrementAndGet()int")
        val counter = java.util.concurrent.atomic.AtomicInteger()
        val order = mutableListOf<String>()
        val fixture = woven {
            wrapOperation<Int>(target, at) { error("predicate should skip first") } where { false }
            wrapOperation<Int>(target, at) { order += "before"; (it.call() + 3).also { order += "after" } }
            wrapOperation<Int>(target, at) { error("predicate should skip middle") } where { false }
            modifyExpressionValue<Int>(target, at) { order += "inner"; it * 2 }
        }
        assertEquals(5, fixture.javaClass.getMethod("increment", counter.javaClass).invoke(fixture, counter))
        assertEquals(1, counter.get())
        assertEquals(listOf("before", "inner", "after"), order)
    }

    @Test
    fun `same invocation transforms arguments and result in one chain`() {
        val fixture = woven {
            modifyArg<Long>(host, 0, max) { it + 7 }
            modifyArgs(host, max) { it[1] = 13L }
            modifyExpressionValue<Long>(host, max) { it * 2 }
        }
        assertEquals(36L, fixture.javaClass.getMethod("wide", Long::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(fixture, 4L, 3L))
    }

    @Test
    fun `woven static call preserves deeper stack and wide slots and can fall through`() {
        val fixture = woven { modifyArg<Long>(host, 1, max) { it + 10 } }
        val method = fixture.javaClass.getMethod("wide", Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
        assertEquals(23L, method.invoke(fixture, 4L, 3L))
        TheatreDispatcher.clear()
        assertEquals(14L, method.invoke(fixture, 4L, 3L))
    }

    @Test
    fun `woven expression sees actual static invocation result`() {
        val fixture = woven {
            modifyExpressionValue<Long>(host, max) { it * 2 }
        }
        assertEquals(18L, fixture.javaClass.getMethod("wide", Long::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(fixture, 4L, 3L))
    }

    @Test
    fun `method constraints order named operations before a higher priority node`() {
        val calls = mutableListOf<String>()
        val entries = ScalpelBuilder().apply {
            priority(100)
            wrapOperation<Long>(host, order = OperationOrder("A")) { calls += "A"; it.call() }
            priority(1)
            wrapOperation<Long>(host, order = OperationOrder("B", before = setOf("${OperationTest::class.java.name}:A"))) {
                calls += "B"
                it.call()
            }
        }.materialize("method", this).second
        entries.forEach { TheatreDispatcher.register(it) }
        TheatreDispatcher.dispatch("$owner.wide(JJ)J@SPLICE", Fixture(), arrayOf(2L, 3L)) { 1L }
        assertEquals(listOf("B", "A"), calls)
    }

    @Test
    fun `explicit argument validation and invalid invoke selectors`() {
        assertThrows(IllegalArgumentException::class.java) { InvokeSite("x.C#<init>()V") }
        assertThrows(IllegalArgumentException::class.java) { InvokeSite("x.C#foo(*)") }
        assertThrows(IllegalArgumentException::class.java) { ScalpelBuilder().modifyArg<Int>(host, -1) { it } }
        assertThrows(IllegalArgumentException::class.java) {
            ScalpelBuilder().modifyExpressionValue<Int>(host, InvokeSite("x.C#foo()V")) { it }
        }
    }

    @Test
    fun `interface void call is invoked once and can be wrapped`() {
        val log = mutableListOf<String>()
        val fixture = woven {
            wrapOperation<Any?>("$owner#sink(java.lang.Runnable)void", InvokeSite("java.lang.Runnable#run()void")) {
                log += "before"
                it.call().also { log += "after" }
            }
        }
        fixture.javaClass.getMethod("sink", Runnable::class.java).invoke(fixture, Runnable { log += "body" })
        assertEquals(listOf("before", "body", "after"), log)
    }

    @Test
    fun `virtual receiver and exception survive without retrying a side effect`() {
        val counter = java.util.concurrent.atomic.AtomicInteger()
        val fixture = woven {
            wrapOperation<Int>("$owner#increment(java.util.concurrent.atomic.AtomicInteger)int",
                InvokeSite("java.util.concurrent.atomic.AtomicInteger#incrementAndGet()int")) {
                check(it.receiver === counter)
                it.call()
                it.call()
            }
        }
        val failure = assertThrows(InvocationTargetException::class.java) {
            fixture.javaClass.getMethod("increment", counter.javaClass).invoke(fixture, counter)
        }
        assertTrue(failure.cause is IllegalStateException)
        assertEquals(1, counter.get())
    }
}

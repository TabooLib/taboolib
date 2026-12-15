package taboolib.module.incision.diagnostic

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.command.IncisionCommandHandler
import taboolib.module.incision.runtime.AdviceEntry
import taboolib.module.incision.runtime.AdviceKind
import taboolib.module.incision.runtime.TheatreDispatcher
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class IncisionDiagnosticsTest {
    private val diagnostic = IncisionDiagnostics
    private val command = IncisionCommandHandler
    private val target = MethodCoordinate("test/Probe", "compute", "()I")

    @AfterEach fun cleanup() = command.clearProfile()

    @Test fun `real dispatcher traces exactly one selected call and does not retain payload details`() {
        val outer = AdviceEntry("outer", AdviceKind.SPLICE, target, 9, { it.resume.proceed() }, pluginName = "Example")
        val inner = AdviceEntry("inner", AdviceKind.SPLICE, target, 1, { it.resume.skip(7) })
        val payload = object { override fun toString(): String = error("payload inspected") }
        TheatreDispatcher.register(outer)
        TheatreDispatcher.register(inner)
        try {
            fun invoke() = TheatreDispatcher.dispatch("${target.signature}@SPLICE", payload, emptyArray())
            assertFalse(diagnostic.enabled)
            assertEquals(7, invoke())
            assertTrue(diagnostic.measurements().isEmpty())
            command.traceNext(target)
            assertEquals(7, invoke())
            assertEquals(7, invoke())
            assertFalse(diagnostic.enabled)
            val events = diagnostic.trace()
            assertEquals(listOf("enter ${target.signature}", "enter Example:outer", "proceed", "enter inner", "skip"), events.take(5))
            assertEquals(3, diagnostic.measurements().size)
            assertTrue(diagnostic.measurements().all { it.calls == 1L })
            assertTrue(command.profile().contains("Example:outer"))
            assertTrue(command.trace().contains("exit inner"))
        } finally {
            TheatreDispatcher.unregister(target, outer.id)
            TheatreDispatcher.unregister(target, inner.id)
        }
    }

    @Test fun `nested targets are isolated and errors rethrow by identity`() {
        val signature = "q\"\\\n\u0000"
        val failure = IllegalArgumentException("private error details")
        diagnostic.start(signature, once = true)
        val thrown = assertThrows(IllegalArgumentException::class.java) {
            diagnostic.invocation(signature) {
                diagnostic.invocation("other") { diagnostic.mark("nested") }
                throw failure
            }
        }
        assertSame(failure, thrown)
        assertEquals(1L, diagnostic.measurements().single().failures)
        val json = command.exportJson()
        assertTrue(json.contains("q\\\"\\\\\\u000a\\u0000"), json)
        assertFalse(json.contains("private error details"))
        assertFalse(json.contains("nested"))
        assertTrue(json.contains("java.lang.IllegalArgumentException"))
    }

    @Test fun `parallel once claims only one invocation and does not suppress other calls`() {
        command.traceNext(target)
        val executor = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val calls = (1..16).map { x -> executor.submit<Int> {
                start.await()
                diagnostic.invocation(target.signature) { x }
            } }
            start.countDown()
            assertEquals((1..16).toList(), calls.map { it.get(5, TimeUnit.SECONDS) })
            assertEquals(1L, diagnostic.measurements().single().calls)
        } finally { executor.shutdownNow() }
    }

    @Test fun `profile keeps bounded windows and reports loaders by identity without calling toString`() {
        command.startProfile()
        val loader = object : ClassLoader() { override fun toString(): String = error("not safe") }
        diagnostic.watchUnload(loader)
        diagnostic.watchUnload(loader)
        repeat(550) { diagnostic.invocation("sample") { Unit } }
        command.stopProfile()
        diagnostic.invocation("sample") { 1 }
        val row = diagnostic.measurements().single()
        assertEquals(550L, row.calls)
        assertTrue(row.p95Ns in 0..row.p99Ns)
        assertTrue(row.p99Ns <= row.totalNs)
        assertEquals(1, diagnostic.loaders().size)
        assertTrue(command.loaders().contains(Integer.toHexString(System.identityHashCode(loader))))
        command.clearProfile()
        assertTrue(diagnostic.loaders().isEmpty())
    }

    @Test fun `offline bytecode diff only reports changed methods`() {
        fun bytes(value: Int): ByteArray = ClassWriter(0).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "demo/Probe", null, "java/lang/Object", null)
            for ((name, opcode) in mapOf("stable" to Opcodes.ICONST_0, "changed" to value)) {
                visitMethod(Opcodes.ACC_STATIC, name, "()I", null, null).apply {
                    visitCode(); visitInsn(opcode); visitInsn(Opcodes.IRETURN); visitMaxs(1, 0); visitEnd()
                }
            }
            visitEnd()
        }.toByteArray()
        val diff = command.diff(bytes(Opcodes.ICONST_1), bytes(Opcodes.ICONST_2))
        assertTrue(diff.contains("@@ changed()I @@"))
        assertTrue(diff.contains("ICONST_1") && diff.contains("ICONST_2"))
        assertFalse(diff.contains("stable"))
    }
}

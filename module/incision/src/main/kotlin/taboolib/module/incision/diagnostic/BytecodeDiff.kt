package taboolib.module.incision.diagnostic

import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.util.Textifier
import org.objectweb.asm.util.TraceMethodVisitor
import java.io.PrintWriter
import java.io.StringWriter

/** Offline, method-level comparison. No class loading, baseline caching or class initialization. */
internal object BytecodeDiff {
    fun compare(before: ByteArray, after: ByteArray): String {
        fun parse(bytes: ByteArray) = ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_DEBUG) }
        fun methods(node: ClassNode) = node.methods.associate { method ->
            val printer = Textifier()
            method.accept(TraceMethodVisitor(printer))
            val text = StringWriter()
            printer.print(PrintWriter(text))
            method.name + method.desc to "access=${method.access}\n$text"
        }
        val original = parse(before)
        val transformed = parse(after)
        require(original.name == transformed.name) { "Different owners: ${original.name} / ${transformed.name}" }
        val a = methods(original)
        val b = methods(transformed)
        return buildString {
            appendLine(original.name)
            for (method in (a.keys + b.keys).sorted()) {
                if (a[method] == b[method]) continue
                appendLine("@@ $method @@")
                a[method]?.lineSequence()?.forEach { appendLine("- $it") }
                b[method]?.lineSequence()?.forEach { appendLine("+ $it") }
            }
        }
    }
}

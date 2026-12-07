package taboolib.verification.probe

import taboolib.common.TabooLib
import taboolib.common.io.getClassesWithAnnotation
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class LiveTestSuite(val name: String, val order: Int = 0)

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class LiveCase(val name: String, val order: Int = 0)

interface LiveSuite

class SkipCaseException(message: String) : RuntimeException(message)

object LiveAssert {

    fun assertTrue(condition: Boolean, message: String) {
        if (!condition) throw AssertionError(message)
    }

    fun assertTrue(condition: Boolean, message: () -> String = { "Expected true" }) {
        if (!condition) throw AssertionError(message())
    }

    fun assertFalse(condition: Boolean, message: String) {
        if (condition) throw AssertionError(message)
    }

    fun assertFalse(condition: Boolean, message: () -> String = { "Expected false" }) {
        if (condition) throw AssertionError(message())
    }

    fun assertEquals(expected: Any?, actual: Any?, message: String) {
        if (expected != actual) throw AssertionError("$message (expected <$expected> but was <$actual>)")
    }

    fun assertEquals(expected: Any?, actual: Any?, message: () -> String = { "Expected <$expected> but was <$actual>" }) {
        if (expected != actual) throw AssertionError(message())
    }

    fun assertNotEquals(unexpected: Any?, actual: Any?, message: String) {
        if (unexpected == actual) throw AssertionError("$message (unexpectedly equal to <$unexpected>)")
    }

    fun assertNotEquals(unexpected: Any?, actual: Any?, message: () -> String = { "Expected value different from <$unexpected>" }) {
        if (unexpected == actual) throw AssertionError(message())
    }

    fun assertSame(expected: Any?, actual: Any?, message: String = "Expected same instance") {
        if (expected !== actual) throw AssertionError("$message (expected <$expected> but was <$actual>)")
    }

    fun <T : Any> assertNotNull(value: T?, message: String): T {
        return value ?: throw AssertionError(message)
    }

    fun <T : Any> assertNotNull(value: T?, message: () -> String = { "Expected non-null value" }): T {
        return value ?: throw AssertionError(message())
    }

    fun assertNull(value: Any?, message: String) {
        if (value != null) throw AssertionError("$message (was <$value>)")
    }

    fun assertNull(value: Any?, message: () -> String = { "Expected null but was <$value>" }) {
        if (value != null) throw AssertionError(message())
    }

    fun skip(reason: String): Nothing = throw SkipCaseException(reason)

    fun fail(message: String): Nothing = throw AssertionError(message)
}

/**
 * 真服 / 真进程内探针执行引擎：
 * 自动基于 6.5 编译期 [org.tabooproject.reflex.index.ClassIndex] 发现所有 `@LiveTestSuite`，
 * 执行全部 `@LiveCase` 并以零依赖 JSON 协议原子落盘，输出 `[PROBE_DONE]` 标记。
 */
object ProbeEngine {

    data class CaseRecord(
        val suite: String,
        val name: String,
        val status: String,
        val durationMs: Long,
        val message: String? = null,
        val stackTrace: String? = null,
    )

    fun runAndWriteReport() {
        val env = System.getProperty("taboolib.probe.env", "unknown")
        val phase = System.getProperty("taboolib.probe.phase", "live")
        val filter = System.getProperty("taboolib.probe.filter", "").trim()
        val reportPath = System.getProperty("taboolib.probe.report", "probe-report.json")
        val filterRegex = if (filter.isEmpty()) null else Regex("^" + Regex.escape(filter).replace("\\*", ".*") + "$")

        val ctx = TabooLib.activeContext()
        val suiteClasses = getClassesWithAnnotation(LiveTestSuite::class.java, ctx)
            .mapNotNull { rc ->
                val cls = rc.toClass()
                val anno = cls.getAnnotation(LiveTestSuite::class.java) ?: return@mapNotNull null
                val instance = rc.getInstance() ?: cls.getDeclaredConstructor().newInstance()
                Triple(anno, cls, instance)
            }
            .sortedWith(compareBy({ it.first.order }, { it.first.name }))

        val records = ArrayList<CaseRecord>()
        for ((suiteAnno, cls, instance) in suiteClasses) {
            val suiteName = suiteAnno.name
            val methods = cls.declaredMethods
                .mapNotNull { m -> m.getAnnotation(LiveCase::class.java)?.let { it to m } }
                .sortedWith(compareBy({ it.first.order }, { it.second.name }))
            for ((caseAnno, method) in methods) {
                val fullId = "$suiteName.${caseAnno.name}"
                if (filterRegex != null && !filterRegex.matches(suiteName) && !filterRegex.matches(fullId)) {
                    continue
                }
                method.isAccessible = true
                val start = System.currentTimeMillis()
                val record = try {
                    method.invoke(instance)
                    CaseRecord(suiteName, caseAnno.name, "PASS", System.currentTimeMillis() - start)
                } catch (ex: Throwable) {
                    val cause = if (ex is InvocationTargetException && ex.targetException != null) ex.targetException else ex
                    val elapsed = System.currentTimeMillis() - start
                    if (cause is SkipCaseException) {
                        CaseRecord(suiteName, caseAnno.name, "SKIP", elapsed, cause.message)
                    } else {
                        val sw = StringWriter()
                        cause.printStackTrace(PrintWriter(sw))
                        CaseRecord(suiteName, caseAnno.name, "FAIL", elapsed, cause.message ?: cause.javaClass.simpleName, sw.toString())
                    }
                }
                records += record
            }
        }

        val outFile = File(reportPath)
        outFile.parentFile?.mkdirs()
        val tmpFile = File(outFile.parentFile ?: File("."), "${outFile.name}.tmp")
        tmpFile.writeText(renderJson(env, phase, records), StandardCharsets.UTF_8)
        if (outFile.exists()) outFile.delete()
        if (!tmpFile.renameTo(outFile)) {
            outFile.writeText(tmpFile.readText(StandardCharsets.UTF_8), StandardCharsets.UTF_8)
            tmpFile.delete()
        }

        val passed = records.count { it.status == "PASS" }
        val failed = records.count { it.status == "FAIL" }
        val skipped = records.count { it.status == "SKIP" }
        println("[PROBE_SUMMARY] env=$env phase=$phase total=${records.size} passed=$passed failed=$failed skipped=$skipped")
        println("[PROBE_DONE]")
    }

    fun writeReport(outFile: File, env: String, phase: String, records: List<CaseRecord>) {
        outFile.parentFile?.mkdirs()
        val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
        tmp.writeText(renderJson(env, phase, records), java.nio.charset.StandardCharsets.UTF_8)
        if (!tmp.renameTo(outFile)) {
            outFile.writeText(tmp.readText(java.nio.charset.StandardCharsets.UTF_8), java.nio.charset.StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    private fun renderJson(env: String, phase: String, records: List<CaseRecord>): String {
        val passed = records.count { it.status == "PASS" }
        val failed = records.count { it.status == "FAIL" }
        val skipped = records.count { it.status == "SKIP" }
        return buildString {
            append('{')
            append("\"environment\":${jsonStr(env)},")
            append("\"phase\":${jsonStr(phase)},")
            append("\"total\":${records.size},")
            append("\"passed\":$passed,")
            append("\"failed\":$failed,")
            append("\"skipped\":$skipped,")
            append("\"cases\":[")
            records.forEachIndexed { idx, r ->
                if (idx > 0) append(',')
                append('{')
                append("\"suite\":${jsonStr(r.suite)},")
                append("\"name\":${jsonStr(r.name)},")
                append("\"status\":${jsonStr(r.status)},")
                append("\"durationMs\":${r.durationMs}")
                if (r.message != null) append(",\"message\":${jsonStr(r.message)}")
                if (r.stackTrace != null) append(",\"stackTrace\":${jsonStr(r.stackTrace)}")
                append('}')
            }
            append("]}")
        }
    }

    private fun jsonStr(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) sb.append(String.format("\\u%04x", ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }
}

package taboolib.verification.kit.live

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 真服 / 真进程探针产出的结构化测试报告，并桥接为 JUnit 5 [DynamicNode] 树。
 */
data class ProbeReport(
    val environment: String = "",
    val phase: String = "",
    val total: Int = 0,
    val passed: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
    val cases: List<CaseResult> = emptyList(),
) {

    data class CaseResult(
        val suite: String = "",
        val name: String = "",
        val status: String = "",
        val durationMs: Long = 0,
        val message: String? = null,
        val stackTrace: String? = null,
    )

    companion object {
        private val gson = Gson()

        fun read(file: File): ProbeReport {
            require(file.isFile) { "Probe report file not found: ${file.absolutePath}" }
            return gson.fromJson(file.readText(StandardCharsets.UTF_8), ProbeReport::class.java)
        }
    }
}

object ProbeReportBridge {

    /** 将一份 [ProbeReport] 映射为按 Suite 分组的 JUnit 5 [DynamicContainer] 列表。 */
    fun toDynamicNodes(report: ProbeReport): List<DynamicNode> {
        val bySuite = report.cases.groupBy { it.suite }
        return bySuite.map { (suiteName, results) ->
            DynamicContainer.dynamicContainer(suiteName, results.map { toDynamicTest(it) })
        }
    }

    private fun toDynamicTest(result: ProbeReport.CaseResult): DynamicTest {
        val label = "${result.name} (${result.durationMs} ms)"
        return DynamicTest.dynamicTest(label) {
            when (result.status) {
                "PASS" -> Unit
                "SKIP" -> assumeTrue(false, result.message ?: "Skipped in ${result.suite}")
                else -> {
                    val detail = buildString {
                        append("[${result.suite}] ${result.name} failed")
                        if (!result.message.isNullOrBlank()) append(": ${result.message}")
                        if (!result.stackTrace.isNullOrBlank()) {
                            appendLine()
                            append(result.stackTrace)
                        }
                    }
                    fail<Unit>(detail)
                }
            }
        }
    }
}

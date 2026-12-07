package taboolib.verification.live

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import taboolib.verification.kit.LocalMavenServer
import taboolib.verification.kit.VerificationIndex
import taboolib.verification.kit.live.ProbePackager
import taboolib.verification.kit.live.ProbeReportBridge
import taboolib.verification.kit.live.RealServerRunner
import java.io.File
import java.nio.file.Files

/**
 * L3 真实独立 Application 平台端到端回归：
 * 以全新子 JVM 进程真实执行 6.5 极薄壳 `App.init()` → `Launcher.launch` → `CorePool/DepPool` → `App.shutdown()`。
 */
class RealApplicationLiveSpec {

    private val index = VerificationIndex.load()

    @TestFactory
    fun `real Application platform child JVM process verification`(): List<DynamicNode> {
        val workDir = Files.createTempDirectory("tb-live-app-").toFile()
        try {
            val result = LocalMavenServer(index).use { repo ->
                val (appJar, mainClass) = ProbePackager.packageAppProbe(
                    outJar = File(workDir, "ProbeApp.jar"),
                    index = index,
                    repoUrl = repo.url,
                    spec = ProbePackager.AppProbeSpec(
                        pluginId = "ProbeApp",
                        pluginPackage = "com.probe.app",
                        modules = listOf("platform-application", "basic-configuration", "basic-submit-chain"),
                        classAndResourceDirs = index.probeOutputDirs("spi") + index.probeOutputDirs("app"),
                    ),
                )
                RealServerRunner.runApplicationProcess(
                    workDir = workDir,
                    appJar = appJar,
                    mainClass = mainClass,
                    reportFile = File(workDir, "probe-app-report.json"),
                )
            }

            val nodes = ArrayList<DynamicNode>()
            nodes += DynamicTest.dynamicTest("Application child JVM exited cleanly with probe report") {
                assertEquals(0, result.exitCode) {
                    "ProbeApp exited with code ${result.exitCode}. Output:\n${result.logs.joinToString("\n")}"
                }
                assertNotNull(result.report) {
                    "ProbeApp produced no report. Output:\n${result.logs.joinToString("\n")}"
                }
                assertTrue(result.report!!.total > 0)
            }
            result.report?.let { report ->
                nodes += DynamicContainer.dynamicContainer("application suites", ProbeReportBridge.toDynamicNodes(report))
            }
            return nodes
        } finally {
            workDir.deleteRecursively()
        }
    }
}

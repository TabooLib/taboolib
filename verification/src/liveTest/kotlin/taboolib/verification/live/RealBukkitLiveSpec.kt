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
 * L3 真实 Bukkit/Paper/Spigot 服务端端到端回归套件：
 * - 100% 离线本地回环 HTTP Maven 仓库直接喂本次构建产物；
 * - 部署 2 个真实 6.5 极薄壳插件（ProbeBukkit + ProbePeer）+ 2 个原生轻插件（probe-light-eco -> probe-light-shop）；
 * - 冷启动验证全模块 LiveSuite + 真实 `/taboo dev list` & `/taboo dev reload ProbeBukkit` 控制台结果校验 + 严格日志错误审计；
 * - 关闭 HTTP 仓库二次温启动，验证 100% 离线缓存命中。
 *
 * 通过 `-PmcTargets=paper-1.21.1,spigot-1.20.4,paper-1.16.5` 可切换多版本断点矩阵；
 * 通过 `-PprobeFilter="common.platform.*"` 可只跑指定模块用例。
 */
class RealBukkitLiveSpec {

    private val index = VerificationIndex.load()

    @TestFactory
    fun `real Bukkit server live verification matrix`(): List<DynamicNode> {
        val targets = System.getProperty("taboolib.live.targets", "paper-1.21.1")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        return targets.map { target -> runTarget(target) }
    }

    private fun runTarget(target: String): DynamicNode {
        val serverJar = RealServerRunner.resolveCachedServerJar(index.rootDir, target)
        val (_, mcVersion) = RealServerRunner.parseTarget(target)
        val apiVersion = RealServerRunner.apiVersionForMc(mcVersion)
        val workDir = Files.createTempDirectory("tb-live-$target-").toFile()

        try {
            val serverPort = RealServerRunner.prepareHeadlessServerDir(workDir)
            RealServerRunner.seedPaperclipCache(index.rootDir, target, workDir)
            val pluginsDir = File(workDir, "plugins")
            val lightDir = File(workDir, "light-plugins")

            val bukkitModules = listOf(
                "platform-bukkit",
                "platform-bukkit-xseries",
                "basic-configuration",
                "basic-submit-chain",
                "minecraft-chat",
                "minecraft-i18n",
                "minecraft-kether",
                "minecraft-effect",
                "minecraft-multiblocks",
                "minecraft-command-helper",
                "minecraft-metrics",
                "minecraft-porticus",
                "bukkit-util",
                "bukkit-ui",
                "bukkit-ui-12100",
                "bukkit-ui-legacy",
                "bukkit-navigation",
                "bukkit-fake-op",
                "bukkit-nms",
                "bukkit-nms-ai",
                "bukkit-nms-legacy",
                "bukkit-nms-stable",
                "bukkit-nms-data-serializer",
                "nms-data-serializer-26",
                "nms-data-serializer-12005",
                "nms-data-serializer-legacy",
                "bukkit-nms-tag",
                "bukkit-nms-tag-modern",
                "bukkit-nms-tag-legacy",
                "database",
                "database-ptc",
                "database-ioc",
                "script-jexl",
            )

            val coldResult: RealServerRunner.ServerRunResult
            val warmResult: RealServerRunner.ServerRunResult
            val coldRequests: Int
            val repoUrl: String

            LocalMavenServer(index).use { repo ->
                repoUrl = repo.url
                ProbePackager.packageBukkitPlugin(
                    outJar = File(pluginsDir, "ProbeBukkit.jar"),
                    index = index,
                    repoUrl = repo.url,
                    spec = ProbePackager.BukkitPluginSpec(
                        pluginId = "ProbeBukkit",
                        pluginPackage = "com.probe.bukkit",
                        modules = bukkitModules,
                        apiVersion = apiVersion,
                        classAndResourceDirs = index.probeOutputDirs("spi") + index.probeOutputDirs("bukkit"),
                    ),
                )
                ProbePackager.packageBukkitPlugin(
                    outJar = File(pluginsDir, "ProbePeer.jar"),
                    index = index,
                    repoUrl = repo.url,
                    spec = ProbePackager.BukkitPluginSpec(
                        pluginId = "ProbePeer",
                        pluginPackage = "com.probe.peer",
                        modules = listOf("platform-bukkit", "minecraft-kether", "bukkit-nms", "bukkit-nms-stable"),
                        apiVersion = apiVersion,
                        classAndResourceDirs = index.probeOutputDirs("spi") + index.probeOutputDirs("peer"),
                    ),
                )
                ProbePackager.packageLightPlugin(
                    outJar = File(lightDir, "probe-light-eco.jar"),
                    index = index,
                    spec = ProbePackager.LightPluginSpec(
                        pluginId = "probe-light-eco",
                        pluginPackage = "com.probe.light.eco",
                        modules = listOf("platform-bukkit", "minecraft-kether", "bukkit-nms", "bukkit-nms-stable"),
                        classAndResourceDirs = index.probeOutputDirs("lightEco"),
                    ),
                )
                ProbePackager.packageLightPlugin(
                    outJar = File(lightDir, "probe-light-shop.jar"),
                    index = index,
                    spec = ProbePackager.LightPluginSpec(
                        pluginId = "probe-light-shop",
                        pluginPackage = "com.probe.light.shop",
                        modules = listOf("platform-bukkit"),
                        classAndResourceDirs = index.probeOutputDirs("lightShop"),
                        depends = listOf("probe-light-eco"),
                    ),
                )

                // Phase 1: 冷启动（完整离线仓库下载 + ASM 重定位 + 全量 LiveSuite + 真玩家 Bot + /taboo dev list & reload）
                coldResult = RealServerRunner.runBukkitServer(
                    workDir = workDir,
                    serverJar = serverJar,
                    target = target,
                    phase = "cold",
                    reportFile = File(workDir, "probe-report-cold.json"),
                    extraJvmArgs = listOf("-Dtaboolib.probe.repo=$repoUrl"),
                    postReportCommands = listOf("taboo dev list", "taboo dev reload ProbeBukkit", "taboo light list"),
                    rootDirForBot = index.rootDir,
                    serverPort = serverPort,
                    playerReportFile = File(workDir, "probe-player-report.json"),
                )
                coldRequests = repo.requestCount
            }
            RealServerRunner.persistPaperclipCache(index.rootDir, target, workDir)

            // Phase 2: 关闭本地 HTTP 仓库后二次温启动（验证 100% 离线缓存命中，含 RuntimeEnvAssets SHA-1 缓存）
            warmResult = RealServerRunner.runBukkitServer(
                workDir = workDir,
                serverJar = serverJar,
                target = target,
                phase = "warm",
                reportFile = File(workDir, "probe-report-warm.json"),
                extraJvmArgs = listOf("-Dtaboolib.probe.repo=$repoUrl"),
            )

            // 始终保留完整服务端冷/温启动日志至 build/live-logs/，便于人工审计
            val logOutDir = File(index.rootDir, "verification/build/live-logs").apply { mkdirs() }
            File(logOutDir, "$target-cold.log").writeText(coldResult.logs.joinToString("\n"))
            File(logOutDir, "$target-warm.log").writeText(warmResult.logs.joinToString("\n"))

            val nodes = ArrayList<DynamicNode>()
            nodes += DynamicTest.dynamicTest("cold start: server booted, served offline repo ($coldRequests reqs), zero fatal/IllegalAccess logs") {
                assertTrue(coldRequests > 0, "Cold start should fetch modules from local repo")
                assertNotNull(coldResult.report) {
                    "Cold start did not produce probe-report-cold.json. Last 80 log lines:\n${coldResult.logs.takeLast(80).joinToString("\n")}"
                }
                assertTrue(coldResult.report!!.total > 0, "Expected at least 1 probe case to execute")
                assertTrue(coldResult.logViolations.isEmpty()) {
                    "Cold start log audit violations:\n${coldResult.logViolations.joinToString("\n")}\n\nLast 60 lines:\n${coldResult.logs.takeLast(60).joinToString("\n")}"
                }
            }
            coldResult.report?.let { report ->
                nodes += DynamicContainer.dynamicContainer("cold start suites", ProbeReportBridge.toDynamicNodes(report))
            }
            coldResult.playerBot?.let { bot ->
                val botNodes = ArrayList<DynamicNode>()
                botNodes += DynamicTest.dynamicTest("Mineflayer real client connected and received real Title, ActionBar, Scoreboard & Team packets") {
                    assertNotNull(bot.report) {
                        "Player bot did not produce probe-player-report.json. Bot logs:\n${bot.botLogs.joinToString("\n")}"
                    }
                    assertNotNull(bot.handoffReport) {
                        "Host handoff verification did not produce probe-handoff-report.json. Tail server logs:\n${coldResult.logs.takeLast(60).joinToString("\n")}"
                    }
                    assertNotNull(bot.quitReport) {
                        "Player bot quit phase did not produce probe-player-quit-report.json. Tail server logs:\n${coldResult.logs.takeLast(60).joinToString("\n")}"
                    }
                    assertTrue(bot.sawTitlePacket) {
                        "Mineflayer client did not observe TITLE packet. Bot logs:\n${bot.botLogs.joinToString("\n")}"
                    }
                    assertTrue(bot.sawActionBarPacket) {
                        "Mineflayer client did not observe ACTION_BAR packet. Bot logs:\n${bot.botLogs.joinToString("\n")}"
                    }
                    assertTrue(bot.sawScoreboardTitlePacket) {
                        "Mineflayer client did not observe SCOREBOARD_TITLE packet. Bot logs:\n${bot.botLogs.joinToString("\n")}"
                    }
                    assertTrue(bot.sawScoreboardRemovedPacket) {
                        "Mineflayer client did not observe SCOREBOARD_REMOVED packet. Bot logs:\n${bot.botLogs.joinToString("\n")}"
                    }
                    assertTrue(bot.sawTeamPacket) {
                        "Mineflayer client did not observe TEAM packet. Bot logs:\n${bot.botLogs.joinToString("\n")}"
                    }
                }
                bot.report?.let { pReport ->
                    botNodes.addAll(ProbeReportBridge.toDynamicNodes(pReport))
                }
                bot.handoffReport?.let { hReport ->
                    botNodes.addAll(ProbeReportBridge.toDynamicNodes(hReport))
                }
                bot.quitReport?.let { qReport ->
                    botNodes.addAll(ProbeReportBridge.toDynamicNodes(qReport))
                }
                nodes += DynamicContainer.dynamicContainer("real player bot (Mineflayer + live host handoff)", botNodes)
            }
            nodes += DynamicTest.dynamicTest("cold start: /taboo dev list, /taboo dev reload ProbeBukkit, and light-plugin survival after host reload") {
                val joined = coldResult.logs.joinToString("\n")
                assertTrue(coldResult.logs.any { it.contains("Active shared-runtime plugins") && it.contains("(2)") }) {
                    "Expected '/taboo dev list' to list 2 active shared-runtime plugins. Tail logs:\n${coldResult.logs.takeLast(50).joinToString("\n")}"
                }
                assertTrue(coldResult.logs.any { it.contains("ProbeBukkit") && it.contains("[HOST]") || it.contains("ProbePeer") && it.contains("[HOST]") }) {
                    "Expected '/taboo dev list' to mark [HOST]. Tail logs:\n${coldResult.logs.takeLast(50).joinToString("\n")}"
                }
                assertTrue(coldResult.logs.any { it.contains("Reloaded") && it.contains("ProbeBukkit") }) {
                    "Expected '/taboo dev reload ProbeBukkit' to report successful reload! Tail logs:\n${coldResult.logs.takeLast(60).joinToString("\n")}"
                }
                assertTrue(joined.contains("probe-light-eco") && joined.contains("probe-light-shop")) {
                    "Expected '/taboo light list' after host reload to still show both light plugins. Tail logs:\n${coldResult.logs.takeLast(60).joinToString("\n")}"
                }
            }
            nodes += DynamicTest.dynamicTest("warm start: 100% offline cache hit with all cases green and zero fatal logs") {
                val warmReport = warmResult.report
                assertNotNull(warmReport) {
                    "Warm start did not produce probe-report-warm.json. Last 60 log lines:\n${warmResult.logs.takeLast(60).joinToString("\n")}"
                }
                assertEquals(0, warmReport!!.failed) {
                    val failedDetails = warmReport.cases
                        .filter { it.status == "FAIL" }
                        .map { "${it.suite} > ${it.name}: ${it.message}" }
                    "Warm start had ${warmReport.failed} failing case(s):\n${failedDetails.joinToString("\n")}"
                }
                assertTrue(warmReport.passed > 0, "Warm start executed 0 passing cases")
                assertTrue(warmResult.logViolations.isEmpty()) {
                    "Warm start log audit violations:\n${warmResult.logViolations.joinToString("\n")}"
                }
            }
            return DynamicContainer.dynamicContainer("[$target]", nodes)
        } finally {
            workDir.deleteRecursively()
        }
    }
}

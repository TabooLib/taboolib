package taboolib.verification.kit.live

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * 真实 Minecraft 服务端（Paper / Spigot）& 独立 Application 进程的纯 Kotlin 运行器。
 * 替代松散的 Python 正则脚手架：负责匹配 JDK、无头启动、执行控制台命令、等待探针报告、审计日志与优雅停服。
 */
object RealServerRunner {

    data class PlayerBotResult(
        val report: ProbeReport?,
        val handoffReport: ProbeReport?,
        val quitReport: ProbeReport?,
        val botLogs: List<String>,
        val sawTitlePacket: Boolean,
        val sawActionBarPacket: Boolean,
        val sawScoreboardTitlePacket: Boolean,
        val sawScoreboardRemovedPacket: Boolean,
        val sawTeamPacket: Boolean,
    )

    data class ServerRunResult(
        val target: String,
        val phase: String,
        val exitCode: Int,
        val logs: List<String>,
        val report: ProbeReport?,
        val logViolations: List<String>,
        val playerBot: PlayerBotResult? = null,
    )

    data class AppRunResult(
        val exitCode: Int,
        val logs: List<String>,
        val report: ProbeReport?,
    )

    fun parseTarget(target: String): Pair<String, String> {
        val idx = target.indexOf('-')
        require(idx > 0) { "Invalid server target '$target' (expected e.g. paper-1.21.1)" }
        return target.substring(0, idx) to target.substring(idx + 1)
    }

    fun resolveCachedServerJar(rootDir: File, target: String): File {
        val jar = File(rootDir, ".e2e/cache/$target.jar")
        require(jar.isFile) {
            "Cached server jar not found: ${jar.absolutePath}. Available targets live under .e2e/cache/."
        }
        return jar
    }

    fun apiVersionForMc(mcVersion: String): String {
        val nums = Regex("\\d+").findAll(mcVersion).map { it.value.toInt() }.toList()
        if (nums.isEmpty()) return ""
        if (nums[0] >= 26) return "${nums[0]}.${nums.getOrElse(1) { 1 }}"
        val minor = nums.getOrElse(1) { 0 }
        return if (minor >= 13) "1.$minor" else ""
    }

    fun findJavaForMc(mcVersion: String): String {
        val nums = Regex("\\d+").findAll(mcVersion).map { it.value.toInt() }.toList()
        val preferred = when {
            nums.isNotEmpty() && nums[0] >= 26 -> listOf(25)
            nums.size >= 2 && nums[0] == 1 && nums[1] <= 16 -> listOf(8, 17)
            nums.size >= 2 && nums[0] == 1 && nums[1] <= 20 -> {
                if (mcVersion.startsWith("1.20.5") || mcVersion.startsWith("1.20.6")) listOf(21) else listOf(17, 21)
            }
            else -> listOf(21, 25)
        }
        for (major in preferred) {
            System.getenv("TABOOLIB_E2E_JAVA_$major")?.let { p ->
                if (File(p).isFile) return p
            }
            for (candidate in listOf(
                File("C:/Program Files/Zulu/zulu-$major/bin/java.exe"),
                File("C:/Program Files/Zulu/zulu-$major/bin/java"),
            )) {
                if (candidate.isFile) return candidate.absolutePath
            }
        }
        val currentHome = System.getProperty("java.home")
        val exe = if (System.getProperty("os.name").lowercase().contains("win")) "bin/java.exe" else "bin/java"
        return File(currentHome, exe).takeIf { it.isFile }?.absolutePath ?: "java"
    }

    /** 复用 `.e2e/cache/paperclip-cache/<target>/` 下的 Paperclip 原包缓存与 MC 语言文件缓存（绝不拷贝 `cache/taboolib` 或 `assets/probe`）。 */
    fun seedPaperclipCache(rootDir: File, target: String, workDir: File) {
        val store = File(rootDir, ".e2e/cache/paperclip-cache/$target")
        if (!store.isDirectory) return
        copyExcludingTabooLib(File(store, "cache"), File(workDir, "cache"))
        copyExcludingTabooLib(File(store, "versions"), File(workDir, "versions"))
        copyMcLanguageAssets(File(store, "assets"), File(workDir, "assets"), parseTarget(target).second)
    }

    /** 将本次 Paperclip 下载并修补好的 `cache/`（排除 `cache/taboolib`）、`versions/` 与 MC 语言文件持久化，供后续测试秒启复用。 */
    fun persistPaperclipCache(rootDir: File, target: String, workDir: File) {
        val store = File(rootDir, ".e2e/cache/paperclip-cache/$target")
        runCatching { copyExcludingTabooLib(File(workDir, "cache"), File(store, "cache")) }
        runCatching { copyExcludingTabooLib(File(workDir, "versions"), File(store, "versions")) }
        runCatching { copyMcLanguageAssets(File(workDir, "assets"), File(store, "assets"), parseTarget(target).second) }
    }

    private fun copyMcLanguageAssets(srcAssetsDir: File, dstAssetsDir: File, mcVersion: String) {
        if (!srcAssetsDir.isDirectory) return
        val digest = java.security.MessageDigest.getInstance("SHA-1")
        for (locale in listOf("zh_cn", "zh_tw", "en_gb")) {
            val hash = digest.digest((mcVersion + locale).toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val rel = "${hash.substring(0, 2)}/$hash"
            val src = File(srcAssetsDir, rel)
            val dst = File(dstAssetsDir, rel)
            if (src.isFile && src.length() > 0 && !dst.exists()) {
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = false)
            }
        }
    }

    private fun copyExcludingTabooLib(srcDir: File, dstDir: File) {
        if (!srcDir.isDirectory) return
        val children = srcDir.listFiles() ?: return
        for (child in children) {
            if (child.name == "taboolib") continue
            val target = File(dstDir, child.name)
            if (child.isDirectory) {
                copyExcludingTabooLib(child, target)
            } else if (!target.exists()) {
                target.parentFile?.mkdirs()
                child.copyTo(target, overwrite = false)
            }
        }
    }

    fun prepareHeadlessServerDir(workDir: File): Int {
        workDir.mkdirs()
        File(workDir, "plugins").mkdirs()
        File(workDir, "light-plugins").mkdirs()
        File(workDir, "eula.txt").writeText("eula=true\n", StandardCharsets.UTF_8)
        val port = findFreePort()
        File(workDir, "server.properties").writeText(
            """
            server-port=$port
            online-mode=false
            spawn-protection=0
            allow-nether=false
            level-type=FLAT
            generate-structures=false
            max-players=5
            view-distance=4
            simulation-distance=4
            spawn-monsters=false
            spawn-animals=false
            spawn-npcs=false
            enable-command-block=false
            snooper-enabled=false
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )
        File(workDir, "bukkit.yml").writeText(
            """
            settings:
              allow-end: false
              update-folder: update
              warn-on-overload: false
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )
        return port
    }

    fun runBukkitServer(
        workDir: File,
        serverJar: File,
        target: String,
        phase: String,
        reportFile: File,
        extraJvmArgs: List<String> = emptyList(),
        postReportCommands: List<String> = emptyList(),
        rootDirForBot: File? = null,
        serverPort: Int = -1,
        playerReportFile: File? = null,
        timeoutSeconds: Long = 180,
    ): ServerRunResult {
        if (reportFile.exists()) reportFile.delete()
        if (playerReportFile != null && playerReportFile.exists()) playerReportFile.delete()
        val (_, mcVersion) = parseTarget(target)
        val javaBin = findJavaForMc(mcVersion)
        val probeFilter = System.getProperty("taboolib.live.filter").orEmpty()
        val enableBot = rootDirForBot != null && serverPort > 0 && playerReportFile != null &&
            MineflayerBotDriver.isAvailableFor(rootDirForBot, mcVersion)

        val handoffReportFile = playerReportFile?.let { File(it.parentFile, "probe-handoff-report.json") }
        val playerQuitReportFile = playerReportFile?.let { File(it.parentFile, "probe-player-quit-report.json") }
        if (handoffReportFile != null && handoffReportFile.exists()) handoffReportFile.delete()
        if (playerQuitReportFile != null && playerQuitReportFile.exists()) playerQuitReportFile.delete()

        val cmd = ArrayList<String>().apply {
            add(javaBin)
            add("-Xms512M")
            add("-Xmx1024M")
            add("-Dtaboolib.probe.report=${reportFile.absolutePath}")
            add("-Dtaboolib.probe.env=$target")
            add("-Dtaboolib.probe.phase=$phase")
            if (enableBot) {
                add("-Dtaboolib.probe.playerReport=${playerReportFile!!.absolutePath}")
                add("-Dtaboolib.probe.handoffReport=${handoffReportFile!!.absolutePath}")
                add("-Dtaboolib.probe.playerQuitReport=${playerQuitReportFile!!.absolutePath}")
            }
            if (probeFilter.isNotEmpty()) add("-Dtaboolib.probe.filter=$probeFilter")
            addAll(extraJvmArgs)
            add("-jar")
            add(serverJar.absolutePath)
            add("--nogui")
        }

        val pb = ProcessBuilder(cmd)
            .directory(workDir)
            .redirectErrorStream(true)
        val process = pb.start()
        val logs = CopyOnWriteArrayList<String>()
        val readerThread = Thread({
            BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    logs.add(line)
                    line = reader.readLine()
                }
            }
        }, "real-server-log-$target-$phase").apply { isDaemon = true; start() }

        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000L
        var reportReady = false
        while (System.currentTimeMillis() < deadline) {
            if (reportFile.isFile && reportFile.length() > 0 && logs.any { it.contains("[PROBE_DONE]") }) {
                reportReady = true
                break
            }
            if (!process.isAlive) break
            Thread.sleep(250)
        }

        var botResult: PlayerBotResult? = null
        var postCommandsExecutedDuringBot = false
        val consoleWriter = process.outputStream.bufferedWriter(StandardCharsets.UTF_8)
        if (process.isAlive && reportReady && enableBot) {
            var sawTitle = false
            var sawActionBar = false
            var sawScoreboardTitle = false
            var sawScoreboardRemoved = false
            var sawTeam = false
            var botLogs: List<String> = emptyList()
            MineflayerBotDriver.connect(rootDirForBot!!, serverPort, "ProbeBot", mcVersion).use { bot ->
                val joinDeadline = System.currentTimeMillis() + 30_000L
                while (System.currentTimeMillis() < joinDeadline && process.isAlive) {
                    if (logs.any { it.contains("[PROBE_PLAYER_JOIN_OK]") }) {
                        break
                    }
                    Thread.sleep(250)
                }
                // 留给 Mineflayer 客户端接收并解析 Title / ActionBar / Scoreboard / Team 数据包
                val packetDeadline = System.currentTimeMillis() + 6_000L
                while (System.currentTimeMillis() < packetDeadline) {
                    if (bot.hasProbe("TITLE") &&
                        bot.hasProbe("ACTION_BAR") &&
                        bot.hasProbe("SCOREBOARD_TITLE") &&
                        bot.hasProbe("SCOREBOARD_REMOVED") &&
                        bot.hasProbe("TEAM")
                    ) break
                    Thread.sleep(150)
                }
                sawTitle = bot.hasProbe("TITLE")
                sawActionBar = bot.hasProbe("ACTION_BAR")
                sawScoreboardTitle = bot.hasProbe("SCOREBOARD_TITLE")
                sawScoreboardRemoved = bot.hasProbe("SCOREBOARD_REMOVED")
                sawTeam = bot.hasProbe("TEAM")

                // 关键 6.5 场景：在真实 Mineflayer 玩家保持在线的状态下执行宿主热重载交接 + 在线包拦截器重注验收
                if (process.isAlive && postReportCommands.isNotEmpty()) {
                    postCommandsExecutedDuringBot = true
                    val initialHost = logs.lastOrNull { it.contains("[PROBE_PROTOCOL_HOST]=") }
                        ?.substringAfter("[PROBE_PROTOCOL_HOST]=")
                        ?.trim()
                        .orEmpty()
                    val liveCmds = ArrayList<String>()
                    liveCmds += "taboo dev list"
                    if (initialHost == "ProbePeer") {
                        liveCmds += "taboo dev reload ProbePeer"
                    }
                    liveCmds += "taboo dev reload ProbeBukkit"
                    liveCmds += "taboo light list"
                    for (consoleCmd in liveCmds) {
                        consoleWriter.write(consoleCmd)
                        consoleWriter.newLine()
                        consoleWriter.flush()
                        Thread.sleep(2200)
                    }
                    // 触发存活宿主 ProbePeer 验证交接后发包拦截、旧监听器防泄漏、记分板存活与入站牌子回包
                    consoleWriter.write("probepeerhandoff")
                    consoleWriter.newLine()
                    consoleWriter.flush()
                    val handoffDeadline = System.currentTimeMillis() + 15_000L
                    while (System.currentTimeMillis() < handoffDeadline && process.isAlive) {
                        if (handoffReportFile!!.isFile && handoffReportFile.length() > 0 && logs.any { it.contains("[PROBE_HANDOFF_DONE]") }) {
                            break
                        }
                        Thread.sleep(200)
                    }
                }
                botLogs = bot.snapshotLogs()
            }
            // Bot 断开连接后等待服务端触发 PlayerQuitEvent 并写出 probe-player-quit-report.json
            val quitDeadline = System.currentTimeMillis() + 15_000L
            while (System.currentTimeMillis() < quitDeadline && process.isAlive) {
                if (playerQuitReportFile!!.isFile && playerQuitReportFile.length() > 0 && logs.any { it.contains("[PROBE_PLAYER_DONE]") }) {
                    break
                }
                Thread.sleep(200)
            }
            val pReport = if (playerReportFile!!.isFile) runCatching { ProbeReport.read(playerReportFile) }.getOrNull() else null
            val hReport = if (handoffReportFile!!.isFile) runCatching { ProbeReport.read(handoffReportFile) }.getOrNull() else null
            val qReport = if (playerQuitReportFile!!.isFile) runCatching { ProbeReport.read(playerQuitReportFile) }.getOrNull() else null
            botResult = PlayerBotResult(
                report = pReport,
                handoffReport = hReport,
                quitReport = qReport,
                botLogs = botLogs,
                sawTitlePacket = sawTitle,
                sawActionBarPacket = sawActionBar,
                sawScoreboardTitlePacket = sawScoreboardTitle,
                sawScoreboardRemovedPacket = sawScoreboardRemoved,
                sawTeamPacket = sawTeam,
            )
        }

        if (process.isAlive) {
            if (reportReady && !postCommandsExecutedDuringBot) {
                for (consoleCmd in postReportCommands) {
                    consoleWriter.write(consoleCmd)
                    consoleWriter.newLine()
                    consoleWriter.flush()
                    Thread.sleep(1500)
                }
            }
            runCatching {
                consoleWriter.write("stop")
                consoleWriter.newLine()
                consoleWriter.flush()
            }
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(10, TimeUnit.SECONDS)
            }
        }
        readerThread.join(5000)

        val exitCode = if (process.isAlive) -1 else process.exitValue()
        val report = if (reportFile.isFile) runCatching { ProbeReport.read(reportFile) }.getOrNull() else null
        val violations = auditServerLogs(logs)
        return ServerRunResult(
            target = target,
            phase = phase,
            exitCode = exitCode,
            logs = logs.toList(),
            report = report,
            logViolations = violations,
            playerBot = botResult,
        )
    }

    fun runApplicationProcess(
        workDir: File,
        appJar: File,
        mainClass: String,
        reportFile: File,
        timeoutSeconds: Long = 90,
    ): AppRunResult {
        workDir.mkdirs()
        if (reportFile.exists()) reportFile.delete()
        val javaHome = System.getProperty("java.home")
        val exe = if (System.getProperty("os.name").lowercase().contains("win")) "bin/java.exe" else "bin/java"
        val javaBin = File(javaHome, exe).takeIf { it.isFile }?.absolutePath ?: "java"
        val probeFilter = System.getProperty("taboolib.live.filter").orEmpty()

        val cmd = ArrayList<String>().apply {
            add(javaBin)
            add("-Xmx512M")
            add("-Dtaboolib.probe.report=${reportFile.absolutePath}")
            add("-Dtaboolib.probe.env=application")
            add("-Dtaboolib.probe.phase=live")
            if (probeFilter.isNotEmpty()) add("-Dtaboolib.probe.filter=$probeFilter")
            add("-cp")
            add(appJar.absolutePath)
            add(mainClass)
            add(appJar.absolutePath)
        }
        val process = ProcessBuilder(cmd)
            .directory(workDir)
            .redirectErrorStream(true)
            .start()
        val logs = CopyOnWriteArrayList<String>()
        val readerThread = Thread({
            BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    logs.add(line)
                    line = reader.readLine()
                }
            }
        }, "real-app-log").apply { isDaemon = true; start() }

        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
        readerThread.join(5000)

        val exitCode = if (process.isAlive) -1 else process.exitValue()
        val report = if (reportFile.isFile) runCatching { ProbeReport.read(reportFile) }.getOrNull() else null
        return AppRunResult(exitCode = exitCode, logs = logs.toList(), report = report)
    }

    private fun auditServerLogs(logs: List<String>): List<String> {
        val violations = ArrayList<String>()
        for (line in logs) {
            if (line.contains("loaded a class") && line.contains("which is not a depend")) {
                violations += "IllegalAccess warning leaked: $line"
            }
            if (line.contains("Error occurred while enabling Probe") ||
                line.contains("Error occurred while disabling Probe") ||
                line.contains("Failed to reload") ||
                line.contains("java.lang.NoClassDefFoundError") ||
                line.contains("java.lang.NoSuchMethodError") ||
                line.contains("java.lang.NoSuchFieldError") ||
                line.contains("java.lang.AbstractMethodError") ||
                line.contains("java.lang.VerifyError") ||
                line.contains("java.lang.LinkageError") ||
                line.contains("Unhandled exception executing command") ||
                (line.contains("ERROR]") && (line.contains("TabooLib") || line.contains("Probe") || line.contains("taboolib")))
            ) {
                violations += "Fatal server error: $line"
            }
        }
        return violations
    }

    private fun findFreePort(): Int = ServerSocket(0).use { it.localPort }
}

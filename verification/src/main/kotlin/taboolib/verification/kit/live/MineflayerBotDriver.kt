package taboolib.verification.kit.live

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * 封装 `scripts/e2e/bot/bot.js`（Mineflayer 真实 Minecraft 客户端）驱动，用于向真服接入真实玩家并采集客户端收包探针。
 */
class MineflayerBotDriver private constructor(
    private val process: Process,
    private val readerThread: Thread,
    private val logs: CopyOnWriteArrayList<String>,
) : AutoCloseable {

    fun hasProbe(name: String): Boolean = logs.any { it.contains("[E2E-PROBE] $name") }

    fun hasSpawned(): Boolean = logs.any { it.contains("已在世界生成") || it.contains("登录成功") }

    fun snapshotLogs(): List<String> = logs.toList()

    override fun close() {
        runCatching {
            if (process.isAlive) {
                process.destroy()
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(3, TimeUnit.SECONDS)
                }
            }
        }
        runCatching { readerThread.join(2000) }
    }

    companion object {

        /** 判断本机是否具备 Node + Mineflayer 环境且目标 MC 版本受当前 Mineflayer 协议支持（1.8 ~ 1.21.4）。 */
        fun isAvailableFor(rootDir: File, mcVersion: String): Boolean {
            if (System.getProperty("taboolib.live.bot", "true").equals("false", ignoreCase = true)) {
                return false
            }
            val botScript = File(rootDir, "scripts/e2e/bot/bot.js")
            val mineflayerDir = File(rootDir, "scripts/e2e/bot/node_modules/mineflayer")
            if (!botScript.isFile || !mineflayerDir.isDirectory) return false
            val nums = Regex("\\d+").findAll(mcVersion).map { it.value.toInt() }.toList()
            if (nums.size < 2 || nums[0] != 1) return false
            val minor = nums[1]
            val patch = nums.getOrElse(2) { 0 }
            return minor in 8..20 || (minor == 21 && patch <= 4)
        }

        fun connect(rootDir: File, port: Int, username: String, mcVersion: String): MineflayerBotDriver {
            val botDir = File(rootDir, "scripts/e2e/bot")
            val botScript = File(botDir, "bot.js")
            val pb = ProcessBuilder("node", botScript.absolutePath, "127.0.0.1", port.toString(), username, mcVersion)
                .directory(botDir)
                .redirectErrorStream(true)
            val process = pb.start()
            val logs = CopyOnWriteArrayList<String>()
            val reader = Thread({
                BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { br ->
                    var line = br.readLine()
                    while (line != null) {
                        logs.add(line)
                        line = br.readLine()
                    }
                }
            }, "mineflayer-bot-$username").apply { isDaemon = true; start() }
            return MineflayerBotDriver(process, reader, logs)
        }
    }
}

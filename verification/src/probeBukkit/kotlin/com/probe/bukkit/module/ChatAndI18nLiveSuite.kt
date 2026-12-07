package com.probe.bukkit.module

import com.google.gson.JsonParser
import org.bukkit.Bukkit
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.function.adaptCommandSender
import taboolib.common.platform.function.getDataFolder
import taboolib.expansion.compileToExpression
import taboolib.module.chat.Components
import taboolib.module.lang.Language
import taboolib.module.lang.asLangText
import taboolib.module.lang.asLangTextOrNull
import taboolib.module.metrics.charts.SimplePie
import taboolib.module.porticus.APIType
import taboolib.module.porticus.Porticus
import taboolib.module.porticus.common.MessageBuilder
import taboolib.module.porticus.common.MessageReader
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertNotNull
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite
import java.io.File
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.util.UUID

@LiveTestSuite("module.minecraft.chat_i18n", order = 110)
object ChatAndI18nLiveSuite : LiveSuite {

    private fun fakeProxyPlayer(locale: String): ProxyPlayer {
        val uuid = UUID.randomUUID()
        return Proxy.newProxyInstance(
            ProxyPlayer::class.java.classLoader,
            arrayOf(ProxyPlayer::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getLocale" -> locale
                "getName" -> "LocalePlayer"
                "getUniqueId" -> uuid
                "isOnline" -> true
                "toString" -> "FakeProxyPlayer($locale)"
                "hashCode" -> uuid.hashCode()
                "equals" -> false
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    else -> null
                }
            }
        } as ProxyPlayer
    }

    @LiveCase("Components serializes valid Minecraft JSON AST with hex color, hoverEvent, and clickEvent")
    fun chatComponentsJsonAst() {
        val comp = Components.text("Prefix ")
            .append("ClickMe")
            .color(java.awt.Color(0xFF, 0x55, 0x00))
            .hoverText("HoverInfo")
            .clickRunCommand("/probecmd ping taboolib")

        val raw = comp.toRawMessage()
        val json = JsonParser().parse(raw).asJsonObject
        val extra = assertNotNull(json.getAsJsonArray("extra"), "Expected 'extra' array in serialized JSON: $raw")
        val clickable = extra.map { it.asJsonObject }.firstOrNull { it.get("text")?.asString == "ClickMe" }
        assertNotNull(clickable, "Expected 'ClickMe' segment in JSON: $raw")
        assertEquals("#ff5500", clickable!!.get("color")?.asString?.lowercase(), "Expected hex color #ff5500: $raw")
        assertNotNull(clickable.get("hoverEvent"), "Expected hoverEvent in JSON: $raw")
        assertNotNull(clickable.get("clickEvent"), "Expected clickEvent in JSON: $raw")
        assertEquals("Prefix ClickMe", comp.toPlainText())
        // 回归：纯换行 SimpleComponent 不得抛出 NPE
        assertTrue(Components.parseSimple("\n").build().toRawMessage().isNotEmpty())
    }

    @LiveCase("minecraft-porticus registers plugin channel, fragments/reassembles messages; minecraft-metrics and script-jexl run in relocated CorePool")
    fun porticusMetricsAndJexlOnLiveServer() {
        // 1. Porticus 真实注册了当前插件专属 Bukkit 通道并初始化 CLIENT API（超长 ID 防截断碰撞）
        assertTrue(
            Porticus.channelId.startsWith("t_probeb") &&
                Porticus.channelId.endsWith(":main") &&
                Porticus.channelId.length <= 20,
            "Unexpected Porticus channelId: ${Porticus.channelId}"
        )
        assertEquals(APIType.CLIENT, Porticus.API.type)
        assertTrue(Bukkit.getMessenger().isIncomingChannelRegistered(Bukkit.getPluginManager().getPlugin("ProbeBukkit")!!, Porticus.channelId))
        val uid = UUID.randomUUID().toString()
        val packets = MessageBuilder.create(arrayOf(uid, "ping", "数据".repeat(6000)))
        assertTrue(packets.size >= 2, "Expected multi-chunk Porticus packets, got ${packets.size}")
        var assembled = MessageReader.read(packets.last())
        for (i in 0 until packets.lastIndex) {
            assembled = MessageReader.read(packets[i])
        }
        assertTrue(assembled.isCompleted())
        assertEquals("ping", assembled.build()[0])

        // 2. Metrics 图表在真实重定位环境下序列化正确
        val pieJson = SimplePie("live_chart") { "ok" }.getRequestJsonObject(null, false).toString()
        assertTrue(pieJson.contains("\"chartId\":\"live_chart\"") && pieJson.contains("\"value\":\"ok\""))

        // 3. script-jexl（依赖运行期自动下载重定位的 commons-jexl3_3_2_1）真实求值
        val evaluated = "base * factor + offset".compileToExpression()
            .eval(mapOf("base" to 12, "factor" to 3, "offset" to 6))
        assertEquals(42, evaluated)
    }

    @LiveCase("minecraft-i18n resolves per-player locales with placeholder substitution, falls back for missing locale, and reloads disk edits")
    fun i18nPlaceholdersFallbackAndReload() {
        // 1. 按玩家真实 locale 渲染对应语言并替换 {0}/{1} 占位符
        val zhPlayer = fakeProxyPlayer("zh_CN")
        val enPlayer = fakeProxyPlayer("en_US")
        val frPlayer = fakeProxyPlayer("fr_FR") // 未配置语言 -> 必须回退到 Language.default (zh_CN)

        assertEquals("欢迎 Steve，等级 7", zhPlayer.asLangText("probe-greeting", "Steve", 7))
        assertEquals("Welcome Steve, level 7", enPlayer.asLangText("probe-greeting", "Steve", 7))
        assertEquals("欢迎 Steve，等级 7", frPlayer.asLangText("probe-greeting", "Steve", 7))
        assertEquals("仅存在于默认语言的值", zhPlayer.asLangTextOrNull("probe-fallback-key"))

        // 2. 修改磁盘上的 zh_CN.yml 并触发 Language.reload()，验证热重载生效
        val console = adaptCommandSender(Bukkit.getConsoleSender())
        val zhFile = File(getDataFolder(), "lang/zh_CN.yml")
        assertTrue(zhFile.isFile, "Expected released lang file at ${zhFile.absolutePath}")
        val original = zhFile.readText(StandardCharsets.UTF_8)
        try {
            zhFile.writeText("probe-greeting: '已重载 {0}-{1}'\n", StandardCharsets.UTF_8)
            Language.reload()
            assertEquals("已重载 Alex-9", zhPlayer.asLangText("probe-greeting", "Alex", 9))
            assertEquals("已重载 Alex-9", console.asLangText("probe-greeting", "Alex", 9))
        } finally {
            zhFile.writeText(original, StandardCharsets.UTF_8)
            Language.reload()
        }
    }
}

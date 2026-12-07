package taboolib.verification.module

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import taboolib.common.platform.Platform
import taboolib.common5.compileJS
import taboolib.expansion.JexlCompiler
import taboolib.expansion.compileToExpression
import taboolib.expansion.compileToScript
import taboolib.module.chat.Components
import taboolib.module.metrics.Metrics
import taboolib.module.metrics.charts.AdvancedBarChart
import taboolib.module.metrics.charts.AdvancedPie
import taboolib.module.metrics.charts.DrilldownPie
import taboolib.module.metrics.charts.MultiLineChart
import taboolib.module.metrics.charts.SimpleBarChart
import taboolib.module.metrics.charts.SimplePie
import taboolib.module.metrics.charts.SingleLineChart
import taboolib.module.porticus.common.ByteUtils
import taboolib.module.porticus.common.MessageBuilder
import taboolib.module.porticus.common.MessageReader
import java.io.StringReader
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.script.ScriptException
import javax.script.SimpleBindings

/**
 * 合并覆盖纯 JVM 可验证的 5 个扩展模块：
 * `script-jexl`、`script-javascript`、`minecraft-chat`、`minecraft-metrics`、`minecraft-porticus`。
 */
class ScriptChatMetricsPorticusSpec {

    class MathNs {
        fun clamp(v: Int, min: Int, max: Int): Int = v.coerceIn(min, max)
    }

    @Test
    fun `script-jexl compiles expressions and scripts with namespaces, strictness, and concurrent evaluation`() {
        val expr = "price * qty - discount".compileToExpression()
        assertEquals(85, expr.eval(mapOf("price" to 20, "qty" to 5, "discount" to 15)))

        val script = "var sum = 0; for (var x : items) { sum = sum + x; } return sum;".compileToScript()
        assertEquals(15, script.eval(mapOf("items" to listOf(1, 2, 3, 4, 5))))

        // 自定义命名空间与严格模式校验
        val strictCompiler = JexlCompiler.new()
            .strict(true)
            .silent(false)
            .antish(true)
            .namespace(mapOf("m" to MathNs()))
        val nsExpr = strictCompiler.compileToExpression("m:clamp(score, 0, 100)")
        assertEquals(100, nsExpr.eval(mapOf("score" to 140)))
        assertEquals(0, nsExpr.eval(mapOf("score" to -5)))
        assertThrows(Exception::class.java) {
            strictCompiler.compileToExpression("undefinedVar + 1").eval(emptyMap())
        }

        // 多线程并发复用同一编译产物
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..20).map { i ->
                pool.submit(Callable { nsExpr.eval(mapOf("score" to i * 10)) as Int })
            }
            assertEquals((1..20).map { (it * 10).coerceIn(0, 100) }, futures.map { it.get() })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `script-javascript compiles via Nashorn from String and Reader with isolated bindings and surfaces syntax errors`() {
        val compiled = "function calc(a, b) { return a * 10 + b; } calc(x, y);".compileJS()
        assertNotNull(compiled, "Nashorn compileJS must produce a CompiledScript")
        val r1 = compiled!!.eval(SimpleBindings(mapOf("x" to 3, "y" to 7))) as Number
        val r2 = compiled.eval(SimpleBindings(mapOf("x" to 9, "y" to 1))) as Number
        assertEquals(37, r1.toInt())
        assertEquals(91, r2.toInt())

        val fromReader = StringReader("prefix + ':' + (n + 1)").compileJS()
        assertNotNull(fromReader)
        assertEquals("tb:42", fromReader!!.eval(SimpleBindings(mapOf("prefix" to "tb", "n" to 41))))

        assertThrows(ScriptException::class.java) { "function broken( {".compileJS() }
    }

    @Test
    fun `minecraft-chat parses nested SimpleComponent with escapes, links, hover, click, and does not NPE on pure newline`() {
        val raw = Components.parseSimple(
            "Hello [\\[Click\\]](hover=Info;cmd=/say hi) and [Link](@ref)\n@ref=hover=RefTip;url=https://example.com"
        ).build()
        val json = raw.toRawMessage()
        assertTrue(json.contains("[Click]"), "Escaped brackets must be preserved: $json")
        assertTrue(json.contains("/say hi"), "Click command must serialize: $json")
        assertTrue(json.contains("https://example.com"), "Link reference must resolve: $json")

        // 回归：纯换行输入此前在 DefaultSimpleComponent.build() 触发 lastBlock!! NPE
        val newlineRaw = Components.parseSimple("\n").build().toRawMessage()
        assertTrue(newlineRaw.isNotEmpty())
        val emptyRaw = Components.parseSimple("").build().toRawMessage()
        assertTrue(emptyRaw.isNotEmpty())
    }

    @Test
    fun `minecraft-metrics serializes all 7 chart types accurately, skips empty data, and guards cross-platform addCustomChart`() {
        val simplePie = SimplePie("edition") { "6.5" }.getRequestJsonObject(null, false)!!
        assertEquals("edition", simplePie.toString().let { assertTrue(it.contains("\"chartId\":\"edition\"")); "edition" })
        assertTrue(simplePie.toString().contains("\"value\":\"6.5\""))

        val emptyPie = SimplePie("empty") { "" }.getRequestJsonObject(null, false)
        assertEquals(null, emptyPie, "Empty SimplePie value must be skipped")

        val advPie = AdvancedPie("lang") { mapOf("zh_CN" to 10, "zero" to 0) }.getRequestJsonObject(null, false)!!.toString()
        assertTrue(advPie.contains("\"zh_CN\":10") && !advPie.contains("zero"))

        val singleLine = SingleLineChart("online") { 42 }.getRequestJsonObject(null, false)!!.toString()
        assertTrue(singleLine.contains("\"value\":42"))

        val multiLine = MultiLineChart("tps") { mapOf("overworld" to 20, "zero" to 0) }.getRequestJsonObject(null, false)!!.toString()
        assertTrue(multiLine.contains("\"overworld\":20") && !multiLine.contains("zero"))

        val drilldown = DrilldownPie("java") { mapOf("Java 21" to mapOf("21.0.3" to 5)) }.getRequestJsonObject(null, false)!!.toString()
        assertTrue(drilldown.contains("\"Java 21\"") && drilldown.contains("\"21.0.3\":5"))

        val simpleBar = SimpleBarChart("modes") { mapOf("survival" to 3) }.getRequestJsonObject(null, false)!!.toString()
        assertTrue(simpleBar.contains("\"survival\":[3]"))

        val advBar = AdvancedBarChart("tiers") { mapOf("vip" to intArrayOf(1, 2)) }.getRequestJsonObject(null, false)!!.toString()
        assertTrue(advBar.contains("\"vip\":[1,2]"))

        // 回归：非当前平台构造 Metrics 时 metricsBase 为 null，调用 addCustomChart 不得 NPE
        val nonMatchingPlatform = if (Platform.CURRENT == Platform.VELOCITY) Platform.BUNGEE else Platform.VELOCITY
        val noopMetrics = Metrics(12345, "1.0.0", nonMatchingPlatform)
        noopMetrics.addCustomChart(SimplePie("noop") { "x" })
    }

    @Test
    fun `minecraft-porticus fragments payloads over 30KB and reassembles out-of-order packets losslessly`() {
        val sample = "TabooLib-Porticus-中文载荷-123"
        assertEquals(sample, ByteUtils.deSerialize(ByteUtils.serialize(sample)))
        assertArrayEquals(arrayOf("a", "中"), ByteUtils.deSerialize(*ByteUtils.serialize("a", "中")))

        // 构造超过 MESSAGE_LENGTH (30000) 的大消息，验证分片数量 >= 3 且乱序到达后完美重组
        val uid = UUID.randomUUID().toString()
        val bigPayload = "载荷Block#".repeat(6000) // ~54KB UTF-8 -> ~72KB Base64 -> 3 chunks
        val packets = MessageBuilder.create(arrayOf(uid, "sync", bigPayload, "end"))
        assertTrue(packets.size >= 3, "Expected >= 3 fragmented packets, got ${packets.size}")

        // 刻意逆序喂给 MessageReader
        val reversed = packets.reversed()
        var msg = MessageReader.read(reversed[0])
        assertFalse(msg.isCompleted(), "Message must not be complete after only 1 chunk")
        for (i in 1 until reversed.lastIndex) {
            msg = MessageReader.read(reversed[i])
            assertFalse(msg.isCompleted())
        }
        msg = MessageReader.read(reversed.last())
        assertTrue(msg.isCompleted(), "Message must complete after receiving final chunk")
        assertArrayEquals(arrayOf("sync", bigPayload, "end"), msg.build())
    }
}

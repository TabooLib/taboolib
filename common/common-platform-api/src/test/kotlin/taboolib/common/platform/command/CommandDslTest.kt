package taboolib.common.platform.command

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.component.CommandBase

class CommandDslTest {

    @Test
    fun `flat arg and optionalArg share single exec with typed values and completion`() {
        val calls = ArrayList<String>()
        val errors = ArrayList<Int>()
        val cmd = CommandBase().apply {
            incorrectCommand { _, _, _, state -> errors += state }
            literal("give") {
                val target = arg("player") { suggestUncheck { listOf("Alice", "Bob") } }
                val item = arg("item") { suggestUncheck { listOf("diamond", "gold") } }
                val amount = optionalArg("amount") { suggestUncheck { listOf("1", "64") } }
                val reason = optionalArg("reason")
                exec {
                    calls += "${ctx[target]}:${ctx[item]}:${ctx[amount]}:${ctx[reason]}|args=$args"
                }
            }
        }

        val sender = recordingSender()
        // 缺必填参触发 incorrectCommand，不误执行
        assertFalse(cmd.dispatch(sender, arrayOf("give"), "test"))
        assertFalse(cmd.dispatch(sender, arrayOf("give", "Alice"), "test"))
        assertEquals(listOf(1, 1), errors)
        assertTrue(calls.isEmpty())

        // 0 / 1 / 2 个可选尾参全部命中同一 exec，且 args 保持所属必选参数值
        assertTrue(cmd.dispatch(sender, arrayOf("give", "Alice", "diamond"), "test"))
        assertTrue(cmd.dispatch(sender, arrayOf("give", "Alice", "diamond", "64"), "test"))
        assertTrue(cmd.dispatch(sender, arrayOf("give", "Alice", "diamond", "64", "vip", "bonus"), "test"))
        assertEquals(
            listOf(
                "Alice:diamond:null:null|args=diamond",
                "Alice:diamond:64:null|args=diamond",
                "Alice:diamond:64:vip bonus|args=diamond",
            ),
            calls,
        )

        // 补全链正常工作
        assertEquals(listOf("give"), cmd.complete(emptyArray()))
        assertEquals(listOf("Alice", "Bob"), cmd.complete(arrayOf("give", "")))
        assertEquals(listOf("diamond", "gold"), cmd.complete(arrayOf("give", "Alice", "")))
        assertEquals(listOf("1", "64"), cmd.complete(arrayOf("give", "Alice", "diamond", "")))
    }

    @Test
    fun `optionalArg without required arg attaches exec directly to literal`() {
        val seen = ArrayList<String?>()
        val cmd = CommandBase().apply {
            literal("list") {
                val filter = optionalArg("filter") { suggestUncheck { listOf("all", "active") } }
                exec { seen += ctx[filter] }
            }
        }

        val sender = recordingSender()
        assertTrue(cmd.dispatch(sender, arrayOf("list"), "test"))
        assertTrue(cmd.dispatch(sender, arrayOf("list", "active"), "test"))
        assertEquals(listOf(null, "active"), seen)
        assertEquals(listOf("all", "active"), cmd.complete(arrayOf("list", "")))
    }

    @Test
    fun `required arg after optionalArg fails fast at build time`() {
        assertThrows(IllegalStateException::class.java) {
            CommandBase().apply {
                literal("bad") {
                    optionalArg("opt")
                    arg("req")
                }
            }
        }
    }

    @Test
    fun `optional dynamic child with explicit executor still overrides parent`() {
        val log = ArrayList<String>()
        val cmd = CommandBase().apply {
            literal("info") {
                dynamic("player") {
                    exec { log += "base:$args" }
                    dynamic("page", optional = true) {
                        exec { log += "override:${ctx["player"]}:$args" }
                    }
                }
            }
        }

        val sender = recordingSender()
        assertTrue(cmd.dispatch(sender, arrayOf("info", "Steve"), "test"))
        assertTrue(cmd.dispatch(sender, arrayOf("info", "Steve", "2"), "test"))
        assertEquals(listOf("base:Steve", "override:Steve:2"), log)
    }

    @Test
    fun `empty literal child does not inherit root executor`() {
        val out = ArrayList<String>()
        val cmd = CommandBase().apply {
            exec { out += "ROOT" }
            literal("broken")
        }

        val sender = recordingSender(out)
        cmd.dispatch(sender, arrayOf("broken"), "test")
        assertFalse(out.contains("ROOT"), "out=$out")
        assertTrue(out.any { it.contains("Empty command") || it.contains("空命令") }, "out=$out")
    }

    @Test
    fun `default incorrectCommand degrades safely without PlatformCommand service`() {
        val out = ArrayList<String>()
        val cmd = CommandBase().apply {
            literal("ping") { exec { out += "pong" } }
        }
        val sender = recordingSender(out)
        assertFalse(cmd.dispatch(sender, arrayOf("nope"), "test"))
        assertTrue(out.any { it.contains("nope") }, "out=$out")
    }

    @Test
    fun `CommandBase setResult and context setResult are isolated per execution`() {
        val cmd = CommandBase().apply {
            literal("ok") { exec {} }
            literal("failBase") { exec { ctx.commandCompound.setResult(false) } }
            literal("failCtx") { exec { ctx.setResult(false) } }
        }
        val sender = recordingSender()
        assertFalse(cmd.dispatch(sender, arrayOf("failBase"), "test"))
        assertFalse(cmd.dispatch(sender, arrayOf("failCtx"), "test"))
        assertTrue(cmd.dispatch(sender, arrayOf("ok"), "test"))
        assertNull(cmd.complete(arrayOf("ok", "")).firstOrNull())
    }

    private fun recordingSender(out: MutableList<String> = ArrayList()): ProxyCommandSender = object : ProxyCommandSender {
        override val origin: Any = this
        override val name: String = "tester"
        override var isOp: Boolean = true
        override fun isOnline(): Boolean = true
        override fun sendMessage(message: String) {
            out += message
        }

        override fun performCommand(command: String): Boolean = false
        override fun hasPermission(permission: String): Boolean = true
    }
}

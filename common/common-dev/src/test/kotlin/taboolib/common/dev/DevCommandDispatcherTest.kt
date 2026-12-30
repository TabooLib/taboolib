package taboolib.common.dev

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.light.LightPluginContainer
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.component.CommandBase
import taboolib.common.platform.command.component.CommandComponentLiteral
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import java.io.File
import java.nio.file.Path

class DevCommandDispatcherTest {

    @AfterEach
    fun tearDown() {
        KernelHooks.resetForTesting()
    }

    @Test
    fun `usage is printed for empty incomplete and unknown commands`() {
        val out = ArrayList<String>()
        val sender = recordingSender(out)

        DevCommandDispatcher.execute(emptyList(), sender)
        assertTrue(out.any { it.contains("Usage:") }, "out=$out")
        assertFalse(out.any { it.contains("/taboo dev reload") }, "out=$out")

        out.clear()
        DevCommandDispatcher.execute(listOf("unknown"), sender, reloader = fakeReloader())
        assertTrue(out.any { it.contains("/taboo dev reload <plugin> [--force]") }, "out=$out")

        out.clear()
        DevCommandDispatcher.execute(listOf("dev"), sender)
        assertTrue(out.any { it.contains("Usage:") }, "out=$out")

        out.clear()
        DevCommandDispatcher.execute(listOf("light", "bogus"), sender)
        assertTrue(out.any { it.contains("Usage:") }, "out=$out")
    }

    @Test
    fun `dev reload respects reloader availability flags and completion`() {
        val out = ArrayList<String>()
        val sender = recordingSender(out)

        // 无 reloader 时隐藏 reload 补全并输出平台降级告警
        assertEquals(listOf("list"), DevCommandDispatcher.complete(listOf("dev", "")))
        assertEquals(emptyList<String>(), DevCommandDispatcher.complete(listOf("dev", "reload", "")))
        DevCommandDispatcher.execute(listOf("dev", "reload", "Demo"), sender, reloader = null, platformName = "Velocity")
        assertTrue(out.any { it.contains("not supported on Velocity") }, "out=$out")

        // 有 reloader 时支持完整补全、缺参提示与 --force / -f 解析
        val calls = ArrayList<Pair<String, Boolean>>()
        val reloader = fakeReloader(
            names = listOf("Zeta", "Alpha"),
            onReload = { name, force ->
                calls += name to force
                DevReloadOutcome(
                    success = name != "Broken",
                    pluginName = name,
                    message = if (name != "Broken") "Reloaded $name" else "Failed $name",
                    warnings = if (force) listOf("forced") else emptyList(),
                )
            }
        )
        assertEquals(listOf("list", "reload"), DevCommandDispatcher.complete(listOf("dev", ""), reloader))
        assertEquals(listOf("Alpha", "Zeta"), DevCommandDispatcher.complete(listOf("dev", "reload", ""), reloader))
        assertEquals(listOf("--force"), DevCommandDispatcher.complete(listOf("dev", "reload", "Alpha", ""), reloader))
        assertEquals(emptyList<String>(), DevCommandDispatcher.complete(listOf("dev", "reload", "Alpha", "--force", ""), reloader))

        out.clear()
        DevCommandDispatcher.execute(listOf("dev", "reload"), sender, reloader)
        assertTrue(out.any { it.contains("/taboo dev reload <plugin> [--force]") }, "out=$out")

        out.clear()
        DevCommandDispatcher.execute(listOf("dev", "reload", "Alpha"), sender, reloader)
        DevCommandDispatcher.execute(listOf("dev", "reload", "Zeta", "--force"), sender, reloader)
        DevCommandDispatcher.execute(listOf("dev", "reload", "Broken", "-f"), sender, reloader)
        assertEquals(listOf("Alpha" to false, "Zeta" to true, "Broken" to true), calls)
        assertTrue(out.any { it == "§a[TabooLib] Reloaded Alpha" }, "out=$out")
        assertTrue(out.any { it == "§e[TabooLib] Warning: forced" }, "out=$out")
        assertTrue(out.any { it == "§c[TabooLib] Failed Broken" }, "out=$out")
    }

    @Test
    fun `light subcommands handle missing container usage completion and multi-container lookup`(@TempDir tempDir: Path) {
        val out = ArrayList<String>()
        val sender = recordingSender(out)

        // 根补全包含 dev 与 light
        assertEquals(listOf("dev", "light", "runtime"), DevCommandDispatcher.complete(emptyList()))
        assertEquals(listOf("list", "load", "reload", "unload"), DevCommandDispatcher.complete(listOf("light", "")))

        // 无活跃容器时提示警告
        DevCommandDispatcher.execute(listOf("light", "list"), sender)
        assertTrue(out.any { it.contains("No active LightPluginContainer registered.") }, "out=$out")

        val hostA = PluginContext("HostA", "1.0", null, null, javaClass.classLoader, Any())
        val hostB = PluginContext("HostB", "1.0", null, null, javaClass.classLoader, Any())
        val dirA = tempDir.resolve("a").toFile().apply { mkdirs() }
        val dirB = tempDir.resolve("b").toFile().apply { mkdirs() }
        File(dirA, "sample-a.jar").writeBytes(ByteArray(0))
        val containerA = LightPluginContainer(hostA, dirA)
        val containerB = LightPluginContainer(hostB, dirB)
        try {
            // 补全覆盖 JAR 列表、--all 与容器 ID
            assertEquals(listOf("sample-a.jar"), DevCommandDispatcher.complete(listOf("light", "load", "")))
            assertEquals(listOf("--all"), DevCommandDispatcher.complete(listOf("light", "reload", "")))
            assertEquals(setOf("HostA", "HostB"), DevCommandDispatcher.complete(listOf("light", "list", "")).toSet())
            assertEquals(setOf("HostA", "HostB"), DevCommandDispatcher.complete(listOf("light", "load", "sample-a.jar", "")).toSet())

            // 缺参统一回退 Usage 帮助
            out.clear()
            DevCommandDispatcher.execute(listOf("light", "load"), sender)
            assertTrue(out.any { it.contains("/taboo light load <jar> [container]") }, "out=$out")

            out.clear()
            DevCommandDispatcher.execute(listOf("light", "reload"), sender)
            assertTrue(out.any { it.contains("/taboo light reload <id|--all> [container]") }, "out=$out")

            out.clear()
            DevCommandDispatcher.execute(listOf("light", "unload"), sender)
            assertTrue(out.any { it.contains("/taboo light unload <id> [container]") }, "out=$out")

            // 多容器未指定 container 给出歧义错误；指定 container 正常执行
            out.clear()
            DevCommandDispatcher.execute(listOf("light", "reload", "--all"), sender)
            assertTrue(out.any { it.contains("Multiple light plugin containers active") }, "out=$out")

            out.clear()
            DevCommandDispatcher.execute(listOf("light", "reload", "all", "HostB"), sender)
            assertTrue(out.any { it.contains("Reloaded 0/0 light plugin(s) in HostB") }, "out=$out")

            out.clear()
            DevCommandDispatcher.execute(listOf("light", "reload", "--all", "HostA"), sender)
            assertTrue(out.any { it.contains("Reloaded 0/1 light plugin(s) in HostA (1 failed).") }, "out=$out")
            assertTrue(out.any { it.startsWith("§c[TabooLib] ") }, "out=$out")

            out.clear()
            DevCommandDispatcher.execute(listOf("light", "list", "HostA"), sender)
            assertTrue(out.any { it.contains("LightPlugins in HostA (0):") }, "out=$out")
            assertFalse(out.any { it.contains("HostB") }, "out=$out")

            out.clear()
            DevCommandDispatcher.execute(listOf("light", "list", "Missing"), sender)
            assertTrue(out.any { it.contains("container 'Missing' not found") }, "out=$out")
        } finally {
            containerA.close()
            containerB.close()
            hostA.close()
            hostB.close()
        }
    }

    @Test
    fun `commandBuilder constructs real CommandBase tree with dev and light literals`() {
        val base = CommandBase().also(DevCommandDispatcher.commandBuilder(reloader = fakeReloader()))
        val rootLiterals = base.children.filterIsInstance<CommandComponentLiteral>().flatMap { it.aliases.toList() }
        assertEquals(listOf("dev", "light", "runtime"), rootLiterals)
    }

    @Test
    fun `runtime reports live values and unload history`() {
        val out = ArrayList<String>()
        val sender = recordingSender(out)
        val owner = PluginContext(Any(), "diagnostics-test", object : ClassLoader() {})
        var tasks = 7
        taboolib.common.runtime.RuntimeDiagnostics.bind(owner, { tasks }, { 4 })
        try {
            DevCommandDispatcher.execute(listOf("runtime", "status"), sender)
            assertTrue(out.any { it.startsWith("diagnostics-test ") && "tasks=7 platformListeners=4 internalListeners=0" in it }, out.toString())
            tasks = 0
            DevCommandDispatcher.execute(listOf("runtime", "tasks"), sender)
            assertTrue("diagnostics-test tasks=0" in out)
            val callback = AutoCloseable { }
            repeat(3) { owner.registerCloseable(callback) }
            DevCommandDispatcher.execute(listOf("runtime", "resources"), sender)
            assertTrue("  3 × ${callback.javaClass.name}" in out, out.toString())
        } finally {
            owner.close()
        }
        DevCommandDispatcher.execute(listOf("runtime", "unload-report"), sender)
        assertTrue(out.any { it.startsWith("diagnostics-test CLOSED") })
    }

    private fun fakeReloader(
        names: List<String> = listOf("Demo"),
        onReload: (String, Boolean) -> DevReloadOutcome = { name, _ -> DevReloadOutcome(true, name, "ok") },
    ): DevPluginReloader = object : DevPluginReloader {
        override fun platformId(): String = "test"
        override fun listPluginNames(): List<String> = names
        override fun reload(pluginName: String, force: Boolean): DevReloadOutcome = onReload(pluginName, force)
    }

    private fun recordingSender(out: MutableList<String>): ProxyCommandSender = object : ProxyCommandSender {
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

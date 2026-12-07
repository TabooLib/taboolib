package com.probe.bukkit.common

import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import taboolib.common.LifeCycle
import taboolib.common.platform.Awake
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.CommandBody
import taboolib.common.platform.command.CommandHeader
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.command.simpleCommand
import taboolib.common.platform.command.subCommand
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertFalse
import taboolib.verification.probe.LiveAssert.assertNotNull
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite
import java.lang.reflect.Proxy

@CommandHeader(name = "probecmd", aliases = ["pcmd"], permission = "probe.cmd.use", permissionDefault = PermissionDefault.TRUE)
object ProbeDemoCommand {

    val invocations = ArrayList<String>()

    @CommandBody
    val ping = subCommand {
        dynamic("who") {
            suggestion<ProxyCommandSender> { _, _ -> listOf("taboolib", "paper", "spigot") }
            execute<ProxyCommandSender> { sender, ctx, _ ->
                invocations += "${sender.name}:${ctx["who"]}"
            }
        }
    }

    @CommandBody(permission = "probe.secret.admin")
    val secret = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            invocations += "secret:${sender.name}"
        }
    }
}

object ProbeSimpleCommandRegistrar {
    val hits = ArrayList<String>()

    @Awake(LifeCycle.ENABLE)
    fun register() {
        simpleCommand("probesimple", permissionDefault = PermissionDefault.TRUE) { sender, args ->
            hits += "${sender.name}:${args.joinToString(",")}"
        }
    }
}

@LiveTestSuite("common.platform.command", order = 50)
object CommandLiveSuite : LiveSuite {

    private fun fakeSender(name: String, perms: Set<String>): CommandSender {
        val console = Bukkit.getConsoleSender()
        return Proxy.newProxyInstance(
            CommandSender::class.java.classLoader,
            arrayOf(CommandSender::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getName" -> name
                "isOp" -> false
                "hasPermission" -> {
                    val p = args?.firstOrNull()?.toString()
                    p != null && p in perms
                }
                "isPermissionSet" -> {
                    val p = args?.firstOrNull()?.toString()
                    p != null && p in perms
                }
                "sendMessage" -> null
                "getServer" -> Bukkit.getServer()
                "toString" -> "FakeSender($name)"
                "hashCode" -> name.hashCode()
                "equals" -> false
                else -> if (args == null) method.invoke(console) else method.invoke(console, *args)
            }
        } as CommandSender
    }

    @LiveCase("dispatches simpleCommand registered programmatically via real Bukkit.dispatchCommand")
    fun dispatchSimpleCommand() {
        ProbeSimpleCommandRegistrar.hits.clear()
        val ok = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "probesimple a b")
        assertTrue(ok) {
            "Expected simpleCommand 'probesimple' to dispatch (hits=${ProbeSimpleCommandRegistrar.hits})"
        }
        assertTrue(ProbeSimpleCommandRegistrar.hits.any { it.endsWith(":a,b") }) {
            "Expected hit ending with ':a,b', got ${ProbeSimpleCommandRegistrar.hits}"
        }
    }

    @LiveCase("dispatches @CommandHeader subcommand and alias while enforcing checked suggestion constraint")
    fun dispatchCommandHeaderAndAlias() {
        ProbeDemoCommand.invocations.clear()
        assertTrue(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "probecmd ping taboolib"))
        assertTrue(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pcmd ping paper"))
        // 非候选值必须被 checked suggestion 拦截
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pcmd ping not-in-list")
        assertEquals(2, ProbeDemoCommand.invocations.size)
        assertTrue(ProbeDemoCommand.invocations[0].endsWith(":taboolib"))
        assertTrue(ProbeDemoCommand.invocations[1].endsWith(":paper"))
    }

    @LiveCase("enforces subcommand permission and computes real Bukkit Tab completion candidates")
    fun permissionEnforcementAndTabCompletion() {
        ProbeDemoCommand.invocations.clear()
        // 从真实 Bukkit CommandMap 取出 TabooLib 注册的命令实例（Paper 26.2+ 的 Bukkit.dispatchCommand 拒绝非原生 CommandSender 动态代理）
        val pluginCmd = Bukkit.getPluginCommand("probecmd") ?: run {
            val field = Bukkit.getServer().javaClass.getDeclaredField("commandMap").apply { isAccessible = true }
            val cmdMap = field.get(Bukkit.getServer()) as org.bukkit.command.CommandMap
            cmdMap.getCommand("probecmd")
        }
        assertNotNull(pluginCmd, "Command 'probecmd' must exist in Bukkit CommandMap")

        val noPerm = fakeSender("guest", setOf("probe.cmd.use"))
        pluginCmd!!.execute(noPerm, "probecmd", arrayOf("secret"))
        assertTrue(ProbeDemoCommand.invocations.isEmpty()) {
            "Sender without 'probe.secret.admin' must not execute secret subcommand, got ${ProbeDemoCommand.invocations}"
        }

        val withPerm = fakeSender("admin", setOf("probe.cmd.use", "probe.secret.admin"))
        pluginCmd.execute(withPerm, "probecmd", arrayOf("secret"))
        assertEquals(listOf("secret:admin"), ProbeDemoCommand.invocations)

        // 验证真实 Bukkit 注册命令的 Tab 补全（兼容 Paper 与 Spigot 1.12~26.x）
        val completions = pluginCmd.tabComplete(Bukkit.getConsoleSender(), "probecmd", arrayOf("ping", "ta"))
        assertTrue("taboolib" in completions) {
            "Expected 'taboolib' in tab completions for 'probecmd ping ta', got $completions"
        }
        assertFalse("paper" in completions) {
            "Prefix 'ta' must filter out 'paper', got $completions"
        }
    }
}

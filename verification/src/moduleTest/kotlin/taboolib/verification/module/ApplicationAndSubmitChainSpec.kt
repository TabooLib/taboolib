package taboolib.verification.module

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.CommandCompleter
import taboolib.common.platform.command.CommandExecutor
import taboolib.common.platform.command.CommandStructure
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.service.PlatformCommand
import taboolib.common.platform.service.PlatformExecutor
import taboolib.expansion.DispatcherType
import taboolib.expansion.submitChain
import taboolib.platform.AppCommand
import taboolib.platform.AppExecutor
import taboolib.verification.common.CommonSandbox
import taboolib.verification.common.WithCommonSandbox
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 覆盖 `platform-application`（AppCommand/AppExecutor）与 `basic-submit-chain` 的真实并发、异常传播与生命周期边界。
 */
@WithCommonSandbox
class ApplicationAndSubmitChainSpec {

    @Test
    fun `AppCommand dispatches aliases, suggests args, unregisters by name without StackOverflow or CME, and isolates on close`(
        sandbox: CommonSandbox,
    ) {
        AppCommand.commands.clear()
        val alpha = sandbox.createPlugin("app-alpha")
        val beta = sandbox.createPlugin("app-beta")
        val cmdA = AppCommand(alpha.ctx)
        val cmdB = AppCommand(beta.ctx)
        PlatformFactory.registerService(PlatformCommand::class.java.name, cmdA, alpha.ctx)
        PlatformFactory.registerService(PlatformCommand::class.java.name, cmdB, beta.ctx)

        val log = CopyOnWriteArrayList<String>()
        val structA = CommandStructure("deploy", listOf("dp"), "", "", "", "", PermissionDefault.TRUE, emptyMap(), false)
        val structB = CommandStructure("status", listOf("st"), "", "", "", "", PermissionDefault.TRUE, emptyMap(), false)

        cmdA.registerCommand(
            structA,
            object : CommandExecutor {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): Boolean {
                    log += "${TabooLib.activeContext().pluginId}:$name:${args.joinToString(",")}"
                    return true
                }
            },
            object : CommandCompleter {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): List<String> {
                    return listOf("prod", "staging").filter { it.startsWith(args.lastOrNull().orEmpty()) }
                }
            },
        ) {}

        cmdB.registerCommand(
            structB,
            object : CommandExecutor {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): Boolean {
                    log += "${TabooLib.activeContext().pluginId}:$name"
                    return true
                }
            },
            object : CommandCompleter {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): List<String> = emptyList()
            },
        ) {}

        try {
            // 执行主名与别名，并验证 ScopedContext 正确传播
            AppCommand.runCommand("deploy prod v2")
            AppCommand.runCommand("dp staging")
            AppCommand.runCommand("status")
            assertEquals(listOf("app-alpha:deploy:prod,v2", "app-alpha:dp:staging", "app-beta:status"), log)

            // 补全路由
            assertEquals(listOf("prod"), AppCommand.suggest("deploy pr"))

            // 回归 1：AppCommand.unregister(name) 此前无限自递归 StackOverflowError
            AppCommand.unregister("deploy")
            assertTrue(AppCommand.commands.none { it.command.name == "deploy" })
            assertTrue(AppCommand.commands.any { it.command.name == "status" })

            // 回归 2：unregisterCommand(primaryName) 此前只查 command.aliases 永远删不掉主名
            cmdB.unregisterCommand("status")
            assertTrue(AppCommand.commands.none { it.command.name == "status" })

            // 回归 3：重新注册多条后调用 unregisterCommands() 不得抛 ConcurrentModificationException
            cmdA.registerCommand(structA, object : CommandExecutor {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>) = true
            }, object : CommandCompleter {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>) = emptyList<String>()
            }) {}
            cmdB.registerCommand(structB, object : CommandExecutor {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>) = true
            }, object : CommandCompleter {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>) = emptyList<String>()
            }) {}

            // 关闭 alpha 仅摘除 alpha 的命令，beta 保留
            alpha.ctx.close()
            assertTrue(AppCommand.commands.none { it.command.name == "deploy" })
            assertTrue(AppCommand.commands.any { it.command.name == "status" })

            cmdB.unregisterCommands()
            assertTrue(AppCommand.commands.isEmpty())
        } finally {
            AppCommand.commands.clear()
        }
    }

    @Test
    fun `AppExecutor uses daemon threads, propagates ScopedContext, and cancels tasks on context close`(sandbox: CommonSandbox) {
        val plugin = sandbox.createPlugin("app-exec")
        val exec = AppExecutor(plugin.ctx)
        PlatformFactory.registerService(PlatformExecutor::class.java.name, exec, plugin.ctx)

        val latch = CountDownLatch(1)
        var capturedId: String? = null
        var isDaemonThread = false
        exec.submit(PlatformExecutor.PlatformRunnable(now = false, async = true, delay = 0, period = 0) {
            capturedId = TabooLib.activeContext().pluginId
            isDaemonThread = Thread.currentThread().isDaemon
            latch.countDown()
        })
        assertTrue(latch.await(3, TimeUnit.SECONDS))
        assertEquals("app-exec", capturedId)
        assertTrue(isDaemonThread, "AppExecutor worker threads must be daemon threads so JVM exits cleanly")

        val periodicTicks = AtomicInteger(0)
        val firstTick = CountDownLatch(1)
        exec.submit(PlatformExecutor.PlatformRunnable(now = false, async = true, delay = 0, period = 1) {
            periodicTicks.incrementAndGet()
            firstTick.countDown()
        })
        assertTrue(firstTick.await(3, TimeUnit.SECONDS))
        plugin.ctx.close()
        val afterClose = periodicTicks.get()
        Thread.sleep(150)
        assertTrue(periodicTicks.get() <= afterClose + 1, "Periodic tasks must stop after PluginContext closes")
    }

    @Test
    fun `submitChain propagates exceptions without deadlocking, auto-cancels failing repeat chains, and aborts when context closes`(
        sandbox: CommonSandbox,
    ) {
        val plugin = sandbox.createPlugin("chain-plugin")
        val exec = AppExecutor(plugin.ctx)
        PlatformFactory.registerService(PlatformExecutor::class.java.name, exec, plugin.ctx)

        // 1. 正常 sync <-> async 切换 + ScopedContext 保留 + repeat 链按条件终止
        val result = plugin.scoped {
            submitChain(DispatcherType.ASYNC) {
                val a = async { "A:${TabooLib.activeContext().pluginId}" }
                val b = sync { "B:${TabooLib.activeContext().pluginId}" }
                var count = 0
                val c = async(period = 1L, now = false, delay = 0L) {
                    count++
                    if (count >= 3) cancel()
                    "C:$count:${TabooLib.activeContext().pluginId}"
                }
                "$a|$b|$c"
            }
        }.get(5, TimeUnit.SECONDS)
        assertEquals("A:chain-plugin|B:chain-plugin|C:3:chain-plugin", result)

        // 2. 回归：链体抛异常必须 completeExceptionally 而非永久挂死 CompletableFuture
        val boomFuture = plugin.scoped {
            submitChain<String>(DispatcherType.ASYNC) {
                sync<String> { throw IllegalStateException("chain-boom") }
            }
        }
        val ex = assertThrows(ExecutionException::class.java) { boomFuture.get(5, TimeUnit.SECONDS) }
        assertTrue(ex.cause is IllegalStateException && ex.cause?.message == "chain-boom")

        // 3. 回归：RepeatChain 回调抛异常必须立刻 cancel 定时任务并透传异常（不死循环刷报错）
        val repeatAttempts = AtomicInteger(0)
        val repeatBoomFuture = plugin.scoped {
            submitChain<String>(DispatcherType.SYNC) {
                sync(period = 1L, now = false, delay = 0L) {
                    if (repeatAttempts.incrementAndGet() == 2) {
                        throw IllegalArgumentException("repeat-boom")
                    }
                    "tick"
                }
            }
        }
        val repEx = assertThrows(ExecutionException::class.java) { repeatBoomFuture.get(5, TimeUnit.SECONDS) }
        assertTrue(repEx.cause is IllegalArgumentException && repEx.cause?.message == "repeat-boom")
        Thread.sleep(150)
        assertEquals(2, repeatAttempts.get(), "Failing repeat chain must cancel immediately instead of retrying forever")

        // 4. 回归：链体在协程挂起恢复时 PluginContext 已关闭，ContextDispatcher 必须交付取消信号，不得永久挂死
        val entered = CountDownLatch(1)
        val syncRan = AtomicInteger(0)
        val midFlightFuture = plugin.scoped {
            submitChain<String>(DispatcherType.ASYNC) {
                async { entered.countDown() }
                wait(120, taboolib.expansion.DurationType.MILLIS)
                sync {
                    syncRan.incrementAndGet()
                    "should-not-run"
                }
            }
        }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        plugin.ctx.close()
        assertThrows(java.util.concurrent.CancellationException::class.java) { midFlightFuture.get(3, TimeUnit.SECONDS) }
        assertEquals(0, syncRan.get(), "Downstream sync block must never run after PluginContext closed")

        // 5. 已关闭的 PluginContext 上发起 submitChain 必须快速失败，不得永久挂死
        val closedFuture = plugin.scoped {
            submitChain<String>(DispatcherType.ASYNC) { "never" }
        }
        assertThrows(java.util.concurrent.CancellationException::class.java) { closedFuture.get(3, TimeUnit.SECONDS) }
    }
}

package taboolib.platform

import net.afyer.afybroker.server.Broker
import net.afyer.afybroker.server.BrokerServer
import net.afyer.afybroker.server.plugin.Command
import net.afyer.afybroker.server.plugin.Event
import net.afyer.afybroker.server.plugin.EventBus
import net.afyer.afybroker.server.plugin.Plugin
import net.afyer.afybroker.server.plugin.PluginDescription
import net.afyer.afybroker.server.plugin.PluginManager
import net.afyer.afybroker.server.scheduler.BrokerScheduler
import net.afyer.afybroker.server.scheduler.ScheduledTask
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import sun.misc.Unsafe
import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.command.CommandCompleter
import taboolib.common.platform.command.CommandExecutor
import taboolib.common.platform.command.CommandStructure
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.function.*
import taboolib.common.runtime.ScopedContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.LifeCycle
import taboolib.common.runtime.PluginContext
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/**
 * AfyBroker 平台共享运行时多插件隔离与卸载清理集成测试：
 * 1. 双插件共享 pinned `platform-afybroker`，各自拥有独立 `PluginContext`、`AfyBrokerIO`、`AfyBrokerExecutor`、
 *    `AfyBrokerListener`、`AfyBrokerCommand`；
 * 2. 事件回调、命令执行、调度任务均自动传播各自的 `ScopedContext`；
 * 3. 卸载插件 A 后自动取消其调度任务、注销监听器与命令、`/taboo`（`DevCommandKernelHook`）宿主平滑交接至插件 B；
 * 4. 最后一个插件卸载后 `/taboo` 自动注销。
 */
class SharedAfyBrokerPlatformTest {

    @TempDir
    lateinit var tempDir: Path

    private val unsafe: Unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe

    @AfterEach
    fun tearDown() {
        KernelHooks.resetForTesting()
        Broker::class.java.getDeclaredField("server").apply { isAccessible = true }.set(null, null)
    }

    private class SampleBrokerEvent(val tag: String) : Event()

    private class RecordingBrokerScheduler(server: BrokerServer) : BrokerScheduler(server) {
        val scheduledTasks = CopyOnWriteArrayList<FakeScheduledTask>()
        val immediateRunnables = CopyOnWriteArrayList<Runnable>()

        class FakeScheduledTask(
            private val id: Int,
            private val owner: Plugin,
            private val task: Runnable,
        ) : ScheduledTask {
            @Volatile
            var cancelled = false

            override fun getId(): Int = id
            override fun getOwner(): Plugin = owner
            override fun getTask(): Runnable = task
            override fun cancel() { cancelled = true }
            fun runNow() { if (!cancelled) task.run() }
        }

        override fun runAsync(owner: Plugin, task: Runnable): ScheduledTask {
            val t = FakeScheduledTask(scheduledTasks.size + 1, owner, task)
            scheduledTasks += t
            t.runNow()
            return t
        }

        override fun schedule(owner: Plugin, task: Runnable, delay: Long, unit: TimeUnit): ScheduledTask {
            val t = FakeScheduledTask(scheduledTasks.size + 1, owner, task)
            scheduledTasks += t
            if (delay == 0L) {
                immediateRunnables += task
                t.runNow()
            }
            return t
        }

        override fun schedule(owner: Plugin, task: Runnable, delay: Long, period: Long, unit: TimeUnit): ScheduledTask {
            val t = FakeScheduledTask(scheduledTasks.size + 1, owner, task)
            scheduledTasks += t
            return t
        }
    }

    private fun createFakeBrokerServer(): Triple<BrokerServer, PluginManager, RecordingBrokerScheduler> {
        val server = unsafe.allocateInstance(BrokerServer::class.java) as BrokerServer
        val pm = PluginManager(server)
        val scheduler = RecordingBrokerScheduler(server)
        BrokerServer::class.java.getDeclaredField("pluginManager").apply { isAccessible = true }.set(server, pm)
        BrokerServer::class.java.getDeclaredField("scheduler").apply { isAccessible = true }.set(server, scheduler)
        Broker::class.java.getDeclaredField("server").apply { isAccessible = true }.set(null, server)
        return Triple(server, pm, scheduler)
    }

    private fun initBrokerPlugin(server: BrokerServer, name: String, version: String, jar: File): Plugin {
        val plugin = unsafe.allocateInstance(Plugin::class.java) as Plugin
        val desc = PluginDescription().apply {
            this.name = name
            this.version = version
            this.main = plugin.javaClass.name
            this.file = jar
        }
        Plugin::class.java.getDeclaredMethod("init", BrokerServer::class.java, PluginDescription::class.java)
            .apply { isAccessible = true }
            .invoke(plugin, server, desc)
        return plugin
    }

    @Test
    fun testDualPluginIsolationCleanupAndDevCommandHostHandoff() {
        val (server, pm, scheduler) = createFakeBrokerServer()
        val jarA = writeResourceJar(tempDir.resolve("BrokerAlpha.jar").toFile(), "hello.txt", "from-alpha")
        val jarB = writeResourceJar(tempDir.resolve("BrokerBeta.jar").toFile(), "hello.txt", "from-beta")
        val dataA = tempDir.resolve("data-alpha").toFile().apply { mkdirs() }
        val dataB = tempDir.resolve("data-beta").toFile().apply { mkdirs() }

        val clA = URLClassLoader(arrayOf(jarA.toURI().toURL()), javaClass.classLoader)
        val clB = URLClassLoader(arrayOf(jarB.toURI().toURL()), javaClass.classLoader)
        try {
            val pluginA = initBrokerPlugin(server, "BrokerAlpha", "1.0.0", jarA)
            val pluginB = initBrokerPlugin(server, "BrokerBeta", "2.0.0", jarB)

            @Suppress("UNCHECKED_CAST")
            val pluginsMap = PluginManager::class.java.getDeclaredField("plugins").apply { isAccessible = true }.get(pm) as MutableMap<String, Plugin>
            pluginsMap["BrokerAlpha"] = pluginA
            pluginsMap["BrokerBeta"] = pluginB

            val runtime = AfyBrokerRuntime()
            val sessionA = runtime.open(PluginContext(pluginA, "BrokerAlpha", clA).pluginVersion("1.0.0").dataFolder(dataA).jarFile(jarA))
            val sessionB = runtime.open(PluginContext(pluginB, "BrokerBeta", clB).pluginVersion("2.0.0").dataFolder(dataB).jarFile(jarB))
            val ctxA = sessionA.context
            val ctxB = sessionB.context

            sessionA.lifeCycle(LifeCycle.CONST); sessionA.lifeCycle(LifeCycle.INIT); sessionA.lifeCycle(LifeCycle.LOAD); sessionA.lifeCycle(LifeCycle.ENABLE); sessionA.scheduleActive()
            sessionB.lifeCycle(LifeCycle.CONST); sessionB.lifeCycle(LifeCycle.INIT); sessionB.lifeCycle(LifeCycle.LOAD); sessionB.lifeCycle(LifeCycle.ENABLE); sessionB.scheduleActive()

            // 1. 资源释放严格读取各自插件的 PluginClassLoader
            val releasedA = releaseResourceFile("hello.txt", ctx = ctxA)
            val releasedB = releaseResourceFile("hello.txt", ctx = ctxB)
            assertEquals("from-alpha", releasedA.readText())
            assertEquals("from-beta", releasedB.readText())

            // 2. 事件监听上下文传播与隔离
            val metrics = taboolib.common.runtime.RuntimeDiagnostics.of(ctxA)
            val beforeListeners = metrics.listenerCount!!
            val seenEvents = CopyOnWriteArrayList<String>()
            registerAfyBrokerListener(SampleBrokerEvent::class.java, 0, false, { ev ->
                seenEvents += "A:${TabooLib.activeContext().pluginId}:${ev.tag}"
            }, ctxA)
            registerAfyBrokerListener(SampleBrokerEvent::class.java, 0, false, { ev ->
                seenEvents += "B:${TabooLib.activeContext().pluginId}:${ev.tag}"
            }, ctxB)
            pm.callEvent(SampleBrokerEvent("ping1"))
            assertTrue(seenEvents.contains("A:BrokerAlpha:ping1"))
            assertTrue(seenEvents.contains("B:BrokerBeta:ping1"))

            // 3. 命令注册与上下文隔离
            val cmdHits = CopyOnWriteArrayList<String>()
            val cmdA = CommandStructure("balpha", emptyList(), "", "", "", "", PermissionDefault.TRUE, emptyMap(), false)
            val cmdB = CommandStructure("bbeta", emptyList(), "", "", "", "", PermissionDefault.TRUE, emptyMap(), false)
            PlatformFactory.getAPI<AfyBrokerCommand>(AfyBrokerCommand::class.java.name, ctxA).registerCommand(cmdA, object : CommandExecutor {
                override fun execute(sender: taboolib.common.platform.ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): Boolean {
                    cmdHits += "A:${TabooLib.activeContext().pluginId}"
                    return true
                }
            }, object : CommandCompleter {
                override fun execute(sender: taboolib.common.platform.ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): List<String>? = emptyList()
            }) {}
            PlatformFactory.getAPI<AfyBrokerCommand>(AfyBrokerCommand::class.java.name, ctxB).registerCommand(cmdB, object : CommandExecutor {
                override fun execute(sender: taboolib.common.platform.ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): Boolean {
                    cmdHits += "B:${TabooLib.activeContext().pluginId}"
                    return true
                }
            }, object : CommandCompleter {
                override fun execute(sender: taboolib.common.platform.ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): List<String>? = emptyList()
            }) {}
            assertTrue(pm.dispatchCommand("balpha"))
            assertTrue(pm.dispatchCommand("bbeta"))
            assertEquals(listOf("A:BrokerAlpha", "B:BrokerBeta"), cmdHits)

            // 4. 调度任务绑定各自上下文并随卸载取消
            val taskSeen = CopyOnWriteArrayList<String>()
            ScopedContext.runWith(ctxA) {
                submit(async = true, delay = 20L, period = 20L) {
                    taskSeen += TabooLib.activeContext().pluginId
                }
            }
            val periodicA = scheduler.scheduledTasks.last { it.owner === pluginA }
            assertFalse(periodicA.cancelled)
            periodicA.runNow()
            assertEquals(listOf("BrokerAlpha"), taskSeen)

            // 5. /taboo 命令存在且初始宿主为 BrokerAlpha
            @Suppress("UNCHECKED_CAST")
            val commandMap = PluginManager::class.java.getDeclaredField("commandMap").apply { isAccessible = true }.get(pm) as Map<String, Command>
            assertNotNull(commandMap["taboo"], "/taboo should be registered on KernelHooks start")
            assertEquals("BrokerAlpha", KernelHooks.getCurrentHost()?.pluginId)
            assertTrue(pm.dispatchCommand("taboo dev list"))

            // 6. 卸载插件 A：取消其任务、注销监听和命令，宿主平滑交接至 BrokerBeta
            assertEquals(1, metrics.taskCount)
            assertEquals(beforeListeners + 1, metrics.listenerCount)
            sessionA.lifeCycle(LifeCycle.DISABLE)
            assertEquals(0, metrics.taskCount)
            assertEquals(0, metrics.listenerCount)
            assertTrue(periodicA.cancelled, "Plugin A scheduled task must be cancelled on disable")
            assertNull(commandMap["balpha"], "Plugin A command must be unregistered on disable")
            assertNotNull(commandMap["bbeta"], "Plugin B command must remain registered")
            assertNotNull(commandMap["taboo"], "/taboo must survive host handoff")
            assertEquals("BrokerBeta", KernelHooks.getCurrentHost()?.pluginId)

            seenEvents.clear()
            pm.callEvent(SampleBrokerEvent("ping2"))
            assertEquals(listOf("B:BrokerBeta:ping2"), seenEvents)

            // 7. 卸载最后一个插件 B：/taboo 自动注销
            sessionB.lifeCycle(LifeCycle.DISABLE)
            assertNull(commandMap["bbeta"])
            assertNull(commandMap["taboo"], "/taboo must be unregistered when last plugin unloads")
        } finally {
            clA.close()
            clB.close()
        }
    }

    private fun writeResourceJar(out: File, entryName: String, content: String): File {
        JarOutputStream(FileOutputStream(out)).use { jos ->
            jos.putNextEntry(JarEntry(entryName))
            jos.write(content.toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
            jos.putNextEntry(JarEntry("META-INF/taboolib/index"))
            jos.write(org.tabooproject.reflex.index.ClassIndexWriter().toByteArray())
            jos.closeEntry()
        }
        return out
    }
}

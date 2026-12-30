package taboolib.platform

import com.velocitypowered.api.command.Command
import com.velocitypowered.api.command.CommandManager
import com.velocitypowered.api.command.CommandMeta
import com.velocitypowered.api.command.CommandSource
import com.velocitypowered.api.command.SimpleCommand
import com.velocitypowered.api.event.EventHandler
import com.velocitypowered.api.event.EventManager
import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.plugin.PluginContainer
import com.velocitypowered.api.plugin.PluginDescription
import com.velocitypowered.api.plugin.PluginManager
import com.velocitypowered.api.plugin.meta.PluginDependency
import com.velocitypowered.api.proxy.ConsoleCommandSource
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.scheduler.ScheduledTask
import com.velocitypowered.api.scheduler.Scheduler
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import taboolib.boot.ClassLoaderRegistry
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.CommandCompleter
import taboolib.common.platform.command.CommandExecutor
import taboolib.common.platform.command.CommandStructure
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.function.getCommandService
import taboolib.common.platform.function.getExecutorService
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformIO
import taboolib.common.platform.service.PlatformListener
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.platform.dev.VelocityPluginHotReloader
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class SharedVelocityPlatformTest {

    @TempDir
    lateinit var tempDir: Path

    /** 模拟真实重定位后的 <pluginPkg>.boot.VelocityPlugin（非 taboolib.platform.VelocityPlugin 子类）。 */
    class RelocatedVelocityEntry(
        val server: ProxyServer,
        val logger: Logger,
        val configDirectory: Path,
    )

    class DemoVelocityEvent(val payload: String)

    private class FakeScheduledTask(val owner: Any, val runnable: Runnable) {
        val cancelled = AtomicBoolean(false)
        val proxy: ScheduledTask = Proxy.newProxyInstance(
            ScheduledTask::class.java.classLoader,
            arrayOf(ScheduledTask::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "plugin" -> owner
                "cancel" -> {
                    cancelled.set(true)
                    null
                }
                else -> null
            }
        } as ScheduledTask
    }

    private class FakeVelocityEnv {
        val consoleMessages = CopyOnWriteArrayList<String>()
        val scheduledTasks = CopyOnWriteArrayList<FakeScheduledTask>()
        val listeners = CopyOnWriteArrayList<Triple<Any, Class<*>, EventHandler<Any>>>()
        val commands = ConcurrentHashMap<String, SimpleCommand>()

        val console: ConsoleCommandSource = Proxy.newProxyInstance(
            ConsoleCommandSource::class.java.classLoader,
            arrayOf(ConsoleCommandSource::class.java)
        ) { _, method, args ->
            when (method.name) {
                "hasPermission" -> true
                "sendMessage" -> {
                    val comp = args?.filterIsInstance<Component>()?.firstOrNull()
                    if (comp != null) {
                        consoleMessages += PlainTextComponentSerializer.plainText().serialize(comp)
                    }
                    null
                }
                else -> null
            }
        } as ConsoleCommandSource

        val scheduler: Scheduler = object : Scheduler {
            override fun buildTask(plugin: Any, runnable: Runnable): Scheduler.TaskBuilder {
                lateinit var builder: Scheduler.TaskBuilder
                builder = Proxy.newProxyInstance(
                    Scheduler.TaskBuilder::class.java.classLoader,
                    arrayOf(Scheduler.TaskBuilder::class.java)
                ) { _, bm, _ ->
                    when (bm.name) {
                        "delay", "repeat", "clearDelay", "clearRepeat" -> builder
                        "schedule" -> {
                            val ft = FakeScheduledTask(plugin, runnable)
                            scheduledTasks += ft
                            ft.proxy
                        }
                        else -> builder
                    }
                } as Scheduler.TaskBuilder
                return builder
            }

            @Suppress("unused")
            fun tasksByPlugin(plugin: Any): Collection<ScheduledTask> {
                return scheduledTasks.filter { it.owner === plugin }.map { it.proxy }
            }
        }

        @Suppress("UNCHECKED_CAST")
        val eventManager: EventManager = Proxy.newProxyInstance(
            EventManager::class.java.classLoader,
            arrayOf(EventManager::class.java)
        ) { _, method, args ->
            when (method.name) {
                "register" -> {
                    if (args.size == 4) {
                        listeners += Triple(args[0]!!, args[1] as Class<*>, args[3] as EventHandler<Any>)
                    }
                    null
                }
                "unregister" -> {
                    val handler = args[1]
                    listeners.removeIf { it.third === handler }
                    null
                }
                "unregisterListeners" -> {
                    val owner = args[0]
                    listeners.removeIf { it.first === owner }
                    null
                }
                else -> null
            }
        } as EventManager

        val commandMetas = ConcurrentHashMap<String, CommandMeta>()

        val commandManager: CommandManager = Proxy.newProxyInstance(
            CommandManager::class.java.classLoader,
            arrayOf(CommandManager::class.java)
        ) { _, method, args ->
            when (method.name) {
                "metaBuilder" -> {
                    val alias = args[0] as String
                    val aliases = ArrayList<String>().apply { add(alias) }
                    var ownerPlugin: Any? = null
                    lateinit var builder: CommandMeta.Builder
                    builder = Proxy.newProxyInstance(
                        CommandMeta.Builder::class.java.classLoader,
                        arrayOf(CommandMeta.Builder::class.java)
                    ) { _, bm, bargs ->
                        when (bm.name) {
                            "aliases" -> {
                                (bargs?.firstOrNull() as? Array<*>)?.filterIsInstance<String>()?.let { aliases.addAll(it) }
                                builder
                            }
                            "plugin" -> {
                                ownerPlugin = bargs?.firstOrNull()
                                builder
                            }
                            "hint" -> builder
                            "build" -> Proxy.newProxyInstance(
                                CommandMeta::class.java.classLoader,
                                arrayOf(CommandMeta::class.java)
                            ) { _, mm, _ ->
                                when (mm.name) {
                                    "getAliases" -> aliases
                                    "getPlugin" -> ownerPlugin
                                    else -> null
                                }
                            } as CommandMeta
                            else -> builder
                        }
                    } as CommandMeta.Builder
                    builder
                }
                "register" -> {
                    if (args[0] is CommandMeta && args[1] is SimpleCommand) {
                        val meta = args[0] as CommandMeta
                        val cmd = args[1] as SimpleCommand
                        for (a in meta.aliases) {
                            commands[a.lowercase()] = cmd
                            commandMetas[a.lowercase()] = meta
                        }
                    } else if (args[0] is String && args[1] is SimpleCommand) {
                        commands[(args[0] as String).lowercase()] = args[1] as SimpleCommand
                    }
                    null
                }
                "unregister" -> {
                    when (val target = args[0]) {
                        is String -> {
                            commands.remove(target.lowercase())
                            commandMetas.remove(target.lowercase())
                        }
                        is CommandMeta -> {
                            for (a in target.aliases) {
                                commands.remove(a.lowercase())
                                commandMetas.remove(a.lowercase())
                            }
                        }
                    }
                    null
                }
                "getAliases" -> commands.keys.toList()
                "getCommandMeta" -> commandMetas[(args[0] as String).lowercase()]
                else -> null
            }
        } as CommandManager

        val pluginsById = LinkedHashMap<String, PluginContainer>()
        val pluginInstances = java.util.IdentityHashMap<Any, PluginContainer>()

        val pluginManager: PluginManager = object : PluginManager {
            @JvmField
            val pluginsById: MutableMap<String, PluginContainer> = this@FakeVelocityEnv.pluginsById

            @JvmField
            val pluginInstances: MutableMap<Any, PluginContainer> = this@FakeVelocityEnv.pluginInstances

            override fun fromInstance(instance: Any): Optional<PluginContainer> = Optional.ofNullable(pluginInstances[instance])
            override fun getPlugin(id: String): Optional<PluginContainer> = Optional.ofNullable(pluginsById[id])
            override fun getPlugins(): Collection<PluginContainer> = pluginsById.values
            override fun isLoaded(id: String): Boolean = pluginsById.containsKey(id)
            override fun addToClasspath(plugin: Any, file: Path) {}
        }

        val server: ProxyServer = Proxy.newProxyInstance(
            ProxyServer::class.java.classLoader,
            arrayOf(ProxyServer::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getScheduler" -> scheduler
                "getEventManager" -> eventManager
                "getCommandManager" -> commandManager
                "getPluginManager" -> pluginManager
                "getConsoleCommandSource" -> console
                "getAllPlayers" -> emptyList<Any>()
                "getAllServers" -> emptyList<Any>()
                else -> null
            }
        } as ProxyServer

        fun fireEvent(ev: Any) {
            for ((_, cls, handler) in listeners) {
                if (cls.isAssignableFrom(ev.javaClass)) {
                    handler.execute(ev)
                }
            }
        }

        fun dispatchCommand(source: CommandSource, raw: String): Boolean {
            val parts = raw.trim().split(Regex("\\s+"))
            val cmd = commands[parts[0].lowercase()] ?: return false
            val args = if (parts.size > 1) parts.drop(1).toTypedArray() else emptyArray()
            val inv = Proxy.newProxyInstance(
                SimpleCommand.Invocation::class.java.classLoader,
                arrayOf(SimpleCommand.Invocation::class.java)
            ) { _, m, _ ->
                when (m.name) {
                    "source" -> source
                    "alias" -> parts[0]
                    "arguments" -> args
                    else -> null
                }
            } as SimpleCommand.Invocation
            cmd.execute(inv)
            return true
        }
    }

    @Test
    fun testRelocatedEntriesMultiPluginIsolationCleanupAndTabooDevCommand() {
        KernelHooks.resetForTesting()
        val env = FakeVelocityEnv()
        val dirA = tempDir.resolve("vel-alpha").toFile().apply { mkdirs() }
        val dirB = tempDir.resolve("vel-beta").toFile().apply { mkdirs() }
        val jarA = writeResourceJar(tempDir.resolve("VelAlpha.jar").toFile(), "conf.yml", "alpha=1")
        val jarB = writeResourceJar(tempDir.resolve("VelBeta.jar").toFile(), "conf.yml", "beta=2")

        val clA = URLClassLoader(arrayOf(jarA.toURI().toURL()), javaClass.classLoader)
        val clB = URLClassLoader(arrayOf(jarB.toURI().toURL()), javaClass.classLoader)
        val entryA = RelocatedVelocityEntry(env.server, LoggerFactory.getLogger("VelAlpha"), dirA.toPath())
        val entryB = RelocatedVelocityEntry(env.server, LoggerFactory.getLogger("VelBeta"), dirB.toPath())

        // 验证非 taboolib.platform.VelocityPlugin 的重定位入口类不再抛出 ClassCastException
        val runtime = VelocityRuntime()
        val sessionA = runtime.open(
            PluginContext(entryA, "vel-alpha", clA)
                .pluginVersion("1.0.0")
                .dataFolder(dirA)
                .jarFile(jarA)
        )
        val sessionB = runtime.open(
            PluginContext(entryB, "vel-beta", clB)
                .pluginVersion("2.0.0")
                .dataFolder(dirB)
                .jarFile(jarB)
        )
        try {
            sessionA.lifeCycle(LifeCycle.ENABLE)
            sessionB.lifeCycle(LifeCycle.ENABLE)

            // 1. IO 与资源释放隔离
            val ioA = PlatformFactory.getService<PlatformIO>(sessionA.context)
            val ioB = PlatformFactory.getService<PlatformIO>(sessionB.context)
            assertEquals("vel-alpha", ioA.pluginId)
            assertEquals("vel-beta", ioB.pluginId)
            assertEquals("alpha=1", ioA.releaseResourceFile("conf.yml", "out.yml", true).readText())
            assertEquals("beta=2", ioB.releaseResourceFile("conf.yml", "out.yml", true).readText())

            // 2. Listener 隔离与 ScopedContext 传播
            val events = CopyOnWriteArrayList<String>()
            PlatformFactory.getService<PlatformListener>(sessionA.context).registerListener(DemoVelocityEvent::class.java, taboolib.common.platform.event.PostOrder.NORMAL) { ev ->
                events += "A:${TabooLib.activeContext().pluginId}:${ev.payload}"
            }
            PlatformFactory.getService<PlatformListener>(sessionB.context).registerListener(DemoVelocityEvent::class.java, taboolib.common.platform.event.PostOrder.NORMAL) { ev ->
                events += "B:${TabooLib.activeContext().pluginId}:${ev.payload}"
            }
            env.fireEvent(DemoVelocityEvent("hello"))
            assertEquals(listOf("A:vel-alpha:hello", "B:vel-beta:hello"), events)

            // 3. Executor ScopedContext 传播与卸载取消
            val taskLog = CopyOnWriteArrayList<String>()
            getExecutorService(sessionA.context).submit(
                PlatformExecutor.PlatformRunnable(now = false, async = true, delay = 1, period = 1) {
                    taskLog += TabooLib.activeContext().pluginId
                }
            )
            val taskA = env.scheduledTasks.last()
            taskA.runnable.run()
            assertEquals(listOf("vel-alpha"), taskLog)

            // 4. Command 隔离 + /taboo dev list 与 /taboo dev reload 提示
            val cmdLog = CopyOnWriteArrayList<String>()
            val structA = CommandStructure("vAlpha", emptyList(), "", "", "", "", PermissionDefault.TRUE, emptyMap(), false)
            val structB = CommandStructure("vBeta", emptyList(), "", "", "", "", PermissionDefault.TRUE, emptyMap(), false)
            val emptyCompleter = object : CommandCompleter {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): List<String>? = emptyList()
            }
            getCommandService(sessionA.context).registerCommand(structA, object : CommandExecutor {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): Boolean {
                    cmdLog += TabooLib.activeContext().pluginId
                    return true
                }
            }, emptyCompleter) {}
            getCommandService(sessionB.context).registerCommand(structB, object : CommandExecutor {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): Boolean {
                    cmdLog += TabooLib.activeContext().pluginId
                    return true
                }
            }, emptyCompleter) {}

            assertTrue(env.dispatchCommand(env.console, "vAlpha"))
            assertTrue(env.dispatchCommand(env.console, "vBeta"))
            assertEquals(listOf("vel-alpha", "vel-beta"), cmdLog)

            assertTrue(env.dispatchCommand(env.console, "taboo dev list"))
            assertTrue(env.consoleMessages.any { it.contains("vel-alpha") && it.contains("[HOST]") }, "Msgs: ${env.consoleMessages}")
            assertTrue(env.consoleMessages.any { it.contains("vel-beta") }, "Msgs: ${env.consoleMessages}")

            env.consoleMessages.clear()
            assertTrue(env.dispatchCommand(env.console, "taboo dev reload nonexistent"))
            assertTrue(env.consoleMessages.any { it.contains("is not loaded") }, "Msgs: ${env.consoleMessages}")

            // 5. 卸载 vel-alpha：任务取消、监听注销、命令注销、/taboo 宿主平滑交接至 vel-beta
            val metrics = taboolib.common.runtime.RuntimeDiagnostics.of(sessionA.context)
            assertEquals(1, metrics.taskCount)
            assertEquals(1, metrics.listenerCount)
            sessionA.lifeCycle(LifeCycle.DISABLE)
            assertEquals(0, metrics.taskCount)
            assertEquals(0, metrics.listenerCount)
            assertTrue(taskA.cancelled.get())
            events.clear()
            env.fireEvent(DemoVelocityEvent("after"))
            assertEquals(listOf("B:vel-beta:after"), events)
            assertFalse(env.dispatchCommand(env.console, "vAlpha"))
            assertTrue(env.dispatchCommand(env.console, "vBeta"))

            env.consoleMessages.clear()
            assertTrue(env.dispatchCommand(env.console, "taboo dev list"))
            assertTrue(env.consoleMessages.any { it.contains("vel-beta") && it.contains("[HOST]") }, "Msgs: ${env.consoleMessages}")

            // 6. 卸载最后一个插件 vel-beta：/taboo 自动注销
            sessionB.lifeCycle(LifeCycle.DISABLE)
            assertFalse(env.dispatchCommand(env.console, "taboo dev list"))
        } finally {
            runCatching { sessionA.close() }
            runCatching { sessionB.close() }
            clA.close()
            clB.close()
            KernelHooks.resetForTesting()
        }
    }

    @Test
    fun testVelocityPlayerEqualsOnQuitResourceCleanupAndUnknownCommandArgumentKey() {
        KernelHooks.resetForTesting()
        val env = FakeVelocityEnv()
        val dirA = tempDir.resolve("vel-pa").toFile().apply { mkdirs() }
        val dirB = tempDir.resolve("vel-pb").toFile().apply { mkdirs() }
        val jarA = writeResourceJar(tempDir.resolve("VelPA.jar").toFile(), "a.txt", "a")
        val jarB = writeResourceJar(tempDir.resolve("VelPB.jar").toFile(), "b.txt", "b")
        val clA = URLClassLoader(arrayOf(jarA.toURI().toURL()), javaClass.classLoader)
        val clB = URLClassLoader(arrayOf(jarB.toURI().toURL()), javaClass.classLoader)
        val entryA = RelocatedVelocityEntry(env.server, LoggerFactory.getLogger("VelPA"), dirA.toPath())
        val entryB = RelocatedVelocityEntry(env.server, LoggerFactory.getLogger("VelPB"), dirB.toPath())

        val runtime = VelocityRuntime()
        val sessionA = runtime.open(PluginContext(entryA, "vel-pa", clA).dataFolder(dirA).jarFile(jarA))
        val sessionB = runtime.open(PluginContext(entryB, "vel-pb", clB).dataFolder(dirB).jarFile(jarB))
        try {
            sessionA.lifeCycle(LifeCycle.ENABLE)
            sessionB.lifeCycle(LifeCycle.ENABLE)

            val uid = java.util.UUID.randomUUID()
            val vPlayer = Proxy.newProxyInstance(
                com.velocitypowered.api.proxy.Player::class.java.classLoader,
                arrayOf(com.velocitypowered.api.proxy.Player::class.java)
            ) { _, method, _ ->
                when (method.name) {
                    "getUniqueId" -> uid
                    "getUsername" -> "VelBot"
                    "getEffectiveLocale" -> null
                    "getPing" -> 15L
                    "hashCode" -> uid.hashCode()
                    "equals" -> false
                    else -> null
                }
            } as com.velocitypowered.api.proxy.Player

            val p1 = taboolib.platform.type.VelocityPlayer(vPlayer, env.server)
            val p2 = taboolib.platform.type.VelocityPlayer(vPlayer, env.server)
            assertEquals(p1, p2, "VelocityPlayer instances for same UUID must be equal")
            assertEquals(p1.hashCode(), p2.hashCode())

            val fired = CopyOnWriteArrayList<String>()
            val throttleHits = java.util.concurrent.atomic.AtomicInteger(0)
            VelocityResources
            val throttle = taboolib.common.runtime.ScopedContext.callWith(sessionA.context) {
                p1.onQuit { fired += "A:${TabooLib.activeContext().pluginId}" }
                taboolib.common.function.throttle<taboolib.common.platform.ProxyPlayer>(60_000L) { throttleHits.incrementAndGet() }
            }
            taboolib.common.runtime.ScopedContext.runWith(sessionB.context) {
                p2.onQuit { fired += "B:${TabooLib.activeContext().pluginId}" }
            }
            throttle(p1)
            throttle(p2)
            assertEquals(1, throttleHits.get(), "Throttle must recognize equal VelocityPlayer instance")

            sessionB.lifeCycle(LifeCycle.DISABLE)

            val disconnect = com.velocitypowered.api.event.connection.DisconnectEvent(
                vPlayer,
                com.velocitypowered.api.event.connection.DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN,
            )
            taboolib.platform.type.VelocityPlayer.onQuit(disconnect)
            taboolib.common.runtime.ScopedContext.runWith(sessionA.context) {
                VelocityResources.onQuit(disconnect)
            }

            assertEquals(listOf("A:vel-pa"), fired)
            assertFalse(throttle.throttleMap.containsKey(p2), "VelocityResources.onQuit must clear ProxyPlayer throttle entry")
            throttle(p2)
            assertEquals(2, throttleHits.get(), "After disconnect cleanup, throttle should fire again")

            // 验证 VelocityCommand.unknownCommand(state = 2) 发送 command.unknown.argument 而非 command.unknown.command
            val sentKeys = CopyOnWriteArrayList<String>()
            val audience = Proxy.newProxyInstance(
                net.kyori.adventure.audience.Audience::class.java.classLoader,
                arrayOf(net.kyori.adventure.audience.Audience::class.java)
            ) { _, method, args ->
                if (method.name == "sendMessage" && args != null && args.isNotEmpty()) {
                    val comp = args[0]
                    if (comp is net.kyori.adventure.text.TranslatableComponent) {
                        sentKeys += comp.key()
                    }
                }
                null
            } as net.kyori.adventure.audience.Audience
            val proxySender = object : ProxyCommandSender {
                override var origin: Any = audience
                override val name: String = "console"
                override var isOp: Boolean = true
                override fun isOnline(): Boolean = true
                override fun sendMessage(message: String) {}
                override fun performCommand(command: String): Boolean = true
                override fun hasPermission(permission: String): Boolean = true
            }
            getCommandService(sessionA.context).unknownCommand(proxySender, "badarg", 2)
            assertTrue("command.unknown.argument" in sentKeys, "Expected command.unknown.argument, got $sentKeys")
        } finally {
            runCatching { sessionA.close() }
            runCatching { sessionB.close() }
            clA.close()
            clB.close()
            KernelHooks.resetForTesting()
        }
    }

    class LifecyclePlugin(val version: String, val log: MutableList<String>) {
        @Subscribe
        fun onInit(@Suppress("UNUSED_PARAMETER") e: ProxyInitializeEvent) {
            log += "init:$version"
        }

        @Subscribe
        fun onShutdown(@Suppress("UNUSED_PARAMETER") e: ProxyShutdownEvent) {
            log += "shutdown:$version"
        }
    }

    @Test
    fun testVelocityPluginHotReloaderGuardrailsLifecycleAndPoolKeepAlive() {
        val env = FakeVelocityEnv()
        val leafJar = writeResourceJar(tempDir.resolve("vel-leaf.jar").toFile(), "velocity-plugin.json", """{"id":"vel-leaf"}""")
        val log = CopyOnWriteArrayList<String>()

        fun makeContainer(
            id: String,
            version: String,
            instance: Any?,
            source: Path? = null,
            deps: Collection<PluginDependency> = emptyList(),
        ): PluginContainer {
            val desc = Proxy.newProxyInstance(
                PluginDescription::class.java.classLoader,
                arrayOf(PluginDescription::class.java)
            ) { _, m, _ ->
                when (m.name) {
                    "getId" -> id
                    "getName" -> Optional.of(id)
                    "getVersion" -> Optional.of(version)
                    "getSource" -> Optional.ofNullable(source)
                    "getDependencies" -> deps
                    else -> null
                }
            } as PluginDescription
            return object : PluginContainer {
                override fun getDescription(): PluginDescription = desc
                override fun getInstance(): Optional<*> = Optional.ofNullable(instance)
            }
        }

        val v1Instance = LifecyclePlugin("1.0.0", log)
        val leafV1 = makeContainer("vel-leaf", "1.0.0", v1Instance, leafJar.toPath())
        val consumer = makeContainer(
            "vel-consumer",
            "1.0.0",
            Any(),
            deps = listOf(PluginDependency("vel-leaf", "", false))
        )
        val builtIn = makeContainer("velocity", "3.3.0", null)

        env.pluginsById["velocity"] = builtIn
        env.pluginsById["vel-leaf"] = leafV1
        env.pluginInstances[v1Instance] = leafV1
        env.pluginsById["vel-consumer"] = consumer

        // 挂载监听器与调度任务以验证卸载阶段自动清理
        env.eventManager.register(v1Instance, DemoVelocityEvent::class.java, PostOrder.NORMAL, EventHandler { })
        env.scheduler.buildTask(v1Instance, Runnable {}).schedule()
        val taskV1 = env.scheduledTasks.last()

        val depPool = ClassLoaderRegistry.acquire("taboolib:deps", javaClass.classLoader, "vel-leaf")
        val corePool = ClassLoaderRegistry.acquire("taboolib:core:6_4", depPool.loader(), "vel-leaf")
        val reloader = object : VelocityPluginHotReloader(env.server) {
            override fun loadPlugin(jarFile: File): PluginContainer {
                // 模拟业务插件卸载后释放租约，验证 pinAll 保活共享层不被关闭
                corePool.close()
                depPool.close()
                val probe = ClassLoaderRegistry.acquireExisting("taboolib:deps", "probe")
                assertNotNull(probe)
                probe!!.close()
                val v2Instance = LifecyclePlugin("2.0.0", log)
                val leafV2 = makeContainer("vel-leaf", "2.0.0", v2Instance, jarFile.toPath())
                env.pluginsById["vel-leaf"] = leafV2
                env.pluginInstances[v2Instance] = leafV2
                return leafV2
            }
        }

        try {
            // 1. 内置虚拟插件拒绝重载
            val virtualRes = reloader.reload("velocity", force = true)
            assertFalse(virtualRes.success)
            assertTrue(virtualRes.message.contains("virtual/built-in"), "Got: ${virtualRes.message}")

            // 2. 硬依赖默认拒绝
            val blocked = reloader.reload("vel-leaf", force = false)
            assertFalse(blocked.success)
            assertTrue(blocked.message.contains("vel-consumer"), "Got: ${blocked.message}")

            // 3. --force 强制热重载：ProxyShutdownEvent -> 清理旧监听/任务/注册表 -> 加载 v2 -> ProxyInitializeEvent
            val reloaded = reloader.reload("vel-leaf", force = true)
            assertTrue(reloaded.success, "Expected success, got: ${reloaded.message}")
            assertTrue(reloaded.warnings.any { it.contains("vel-consumer") })
            assertEquals(listOf("shutdown:1.0.0", "init:2.0.0"), log)
            assertTrue(taskV1.cancelled.get(), "Old scheduled task should be cancelled")
            assertTrue(env.listeners.none { it.first === v1Instance }, "Old listeners should be unregistered")
            assertEquals("2.0.0", env.pluginsById["vel-leaf"]?.description?.version?.orElse(null))
        } finally {
            ClassLoaderRegistry.forceCloseAll("taboolib:")
        }
    }

    private fun writeResourceJar(out: File, entryName: String, content: String): File {
        JarOutputStream(FileOutputStream(out)).use { jos ->
            jos.putNextEntry(JarEntry(entryName))
            jos.write(content.toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
        }
        return out
    }
}

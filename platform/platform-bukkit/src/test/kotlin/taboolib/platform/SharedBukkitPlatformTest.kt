package taboolib.platform

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Server
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.PluginCommand
import org.bukkit.command.SimpleCommandMap
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.player.AsyncPlayerPreLoginEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.*
import org.bukkit.scheduler.BukkitScheduler
import org.bukkit.scheduler.BukkitTask
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import taboolib.common.BinaryCache
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.io.digest
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.Plugin as TabooPlugin
import taboolib.common.platform.Releasable
import taboolib.common.platform.service.PlatformIO
import taboolib.common.platform.command.CommandCompleter
import taboolib.common.platform.command.CommandExecutor
import taboolib.common.platform.command.CommandStructure
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.event.EventPriority
import taboolib.common.platform.function.*
import taboolib.common.runtime.MissingPluginContextException
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.kernel.KernelHostHandler
import taboolib.platform.util.submit
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * 6.5.0 平台层共享运行时集成测试：
 * 1. 验证两个使用零 L2 符号原生 Plugin 代理（非 BukkitPlugin 子类）的插件共享同一套 L2 平台服务类时：
 *    IO（日志、目录、跨 JAR 资源释放）、TabooLib.getClass 软依赖可见性、Plugin 实例、生命周期互不串扰；
 * 2. 验证 BukkitExecutor / BukkitListener / BukkitCommand 在脱栈后台线程、事件触发与命令执行中自动传播 ScopedContext；
 * 3. 验证卸载首个插件（sessionA.lifeCycle(LifeCycle.DISABLE)）后：定时任务全部 cancel、监听器注销、命令精准移除且不误删另一插件覆盖的同名命令、
 *    另一插件继续正常工作，且卸载插件的原生 Plugin 与 ClassLoader 被 GC 完整回收。
 */
class SharedBukkitPlatformTest {

    @TempDir
    lateinit var tempDir: Path

    class TestBukkitEvent(val payload: String) : Event() {
        override fun getHandlers(): HandlerList = HANDLERS

        companion object {
            private val HANDLERS = HandlerList()

            @JvmStatic
            fun getHandlerList(): HandlerList = HANDLERS
        }
    }

    private data class ScheduledTaskRecord(
        val id: Int,
        val owner: Plugin,
        val runnable: Runnable,
        val async: Boolean,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    ) {
        fun toBukkitTask(): BukkitTask {
            val rec = this
            return Proxy.newProxyInstance(
                BukkitTask::class.java.classLoader,
                arrayOf(BukkitTask::class.java)
            ) { _, method, _ ->
                when (method.name) {
                    "getTaskId" -> rec.id
                    "getOwner" -> rec.owner
                    "isSync" -> !rec.async
                    "isCancelled" -> rec.cancelled.get()
                    "cancel" -> {
                        rec.cancelled.set(true)
                        null
                    }
                    "toString" -> "MockBukkitTask(${rec.id})"
                    else -> null
                }
            } as BukkitTask
        }
    }

    private class MockCommandMap(server: Server) : SimpleCommandMap(server) {
        init {
            val inner = knownCommands
            val wrapped = object : HashMap<String, Command>() {
                override fun put(key: String, value: Command): Command? {
                    val prev = super.put(key, value)
                    onCommandPutHook.get()?.invoke(key, value)
                    return prev
                }
            }
            wrapped.putAll(inner)
            val field = SimpleCommandMap::class.java.getDeclaredField("knownCommands").apply { isAccessible = true }
            field.set(this, wrapped)
        }

        fun known(): MutableMap<String, Command> = knownCommands
    }

    companion object {
        private val nextTaskId = AtomicInteger(1)
        private val scheduledTasks = CopyOnWriteArrayList<ScheduledTaskRecord>()
        internal val registeredPlugins = CopyOnWriteArrayList<Plugin>()
        private val onScheduleHook = AtomicReference<((Plugin) -> Unit)?>(null)
        private val onRegisterEventHook = AtomicReference<((Plugin) -> Unit)?>(null)
        private val onCommandPutHook = AtomicReference<((String, Command) -> Unit)?>(null)
        private lateinit var mockCommandMap: MockCommandMap
        private lateinit var mockServer: Server

        @JvmStatic
        @BeforeAll
        fun setupMockBukkitServer() {
            val existing = runCatching { Bukkit.getServer() }.getOrNull()
            if (existing != null) {
                mockServer = existing
                return
            }
            val serverLogger = Logger.getLogger("MockBukkitServer").apply { useParentHandlers = false }
            val servicesManager = Proxy.newProxyInstance(
                ServicesManager::class.java.classLoader,
                arrayOf(ServicesManager::class.java)
            ) { _, method, _ ->
                when (method.name) {
                    "getKnownServices" -> emptyList<Class<*>>()
                    else -> null
                }
            } as ServicesManager

            val scheduler = Proxy.newProxyInstance(
                BukkitScheduler::class.java.classLoader,
                arrayOf(BukkitScheduler::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "runTask", "runTaskLater", "runTaskTimer" -> {
                        val owner = args[0] as Plugin
                        val runnable = args[1] as Runnable
                        onScheduleHook.get()?.invoke(owner)
                        val rec = ScheduledTaskRecord(nextTaskId.getAndIncrement(), owner, runnable, async = false)
                        scheduledTasks.add(rec)
                        rec.toBukkitTask()
                    }
                    "runTaskAsynchronously", "runTaskLaterAsynchronously", "runTaskTimerAsynchronously" -> {
                        val owner = args[0] as Plugin
                        val runnable = args[1] as Runnable
                        onScheduleHook.get()?.invoke(owner)
                        val rec = ScheduledTaskRecord(nextTaskId.getAndIncrement(), owner, runnable, async = true)
                        scheduledTasks.add(rec)
                        rec.toBukkitTask()
                    }
                    "cancelTask" -> {
                        val id = args[0] as Int
                        scheduledTasks.filter { it.id == id }.forEach { it.cancelled.set(true) }
                        null
                    }
                    else -> null
                }
            } as BukkitScheduler

            var pluginManagerHolder: PluginManager? = null

            mockServer = Proxy.newProxyInstance(
                Server::class.java.classLoader,
                arrayOf(Server::class.java)
            ) { _, method, _ ->
                when (method.name) {
                    "getName" -> "MockPaper"
                    "getVersion" -> "git-MockPaper-1 (MC: 1.21.1)"
                    "getBukkitVersion" -> "1.21.1-R0.1-SNAPSHOT"
                    "getOnlineMode" -> true
                    "isPrimaryThread" -> true
                    "getLogger" -> serverLogger
                    "getScheduler" -> scheduler
                    "getServicesManager" -> servicesManager
                    "getPluginManager" -> pluginManagerHolder
                    "getOnlinePlayers" -> emptyList<Any>()
                    "getWorlds" -> emptyList<Any>()
                    else -> null
                }
            } as Server

            mockCommandMap = MockCommandMap(mockServer)
            val permissions = HashMap<String, org.bukkit.permissions.Permission>()

            val pmImpl = object : PluginManager by (Proxy.newProxyInstance(
                PluginManager::class.java.classLoader,
                arrayOf(PluginManager::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "registerEvent" -> {
                        val eventClass = args[0] as Class<*>
                        val listener = args[1] as Listener
                        val priority = args[2] as org.bukkit.event.EventPriority
                        val executor = args[3] as EventExecutor
                        val plugin = args[4] as Plugin
                        val ignoreCancelled = if (args.size > 5) args[5] as Boolean else false
                        val handlerList = eventClass.getMethod("getHandlerList").invoke(null) as HandlerList
                        handlerList.register(RegisteredListener(listener, executor, priority, plugin, ignoreCancelled))
                        onRegisterEventHook.get()?.invoke(plugin)
                        null
                    }
                    "getPermission" -> permissions[args[0] as String]
                    "addPermission" -> {
                        val perm = args[0] as org.bukkit.permissions.Permission
                        permissions[perm.name] = perm
                        null
                    }
                    "recalculatePermissionDefaults" -> null
                    "getDefaultPermSubscriptions" -> emptySet<Any>()
                    "getPermissionSubscriptions" -> emptySet<org.bukkit.permissions.Permissible>()
                    "getPlugins" -> registeredPlugins.toTypedArray()
                    "getPlugin" -> registeredPlugins.firstOrNull { it.name == args[0] }
                    else -> null
                }
            } as PluginManager) {
                @Suppress("unused")
                val commandMap: SimpleCommandMap = mockCommandMap
            }
            pluginManagerHolder = pmImpl

            Bukkit.setServer(mockServer)
        }
    }

    private class PluginFixture(
        val name: String,
        val version: String,
        val dataFolder: File,
        val jarFile: File,
        val classLoader: URLClassLoader,
        val logs: CopyOnWriteArrayList<String>,
        val nativePlugin: Plugin,
    )

    private fun createPluginFixture(
        name: String,
        version: String,
        configContent: String,
        softDepClassName: String,
    ): PluginFixture {
        val dataFolder = tempDir.resolve("plugins/$name").toFile().apply { mkdirs() }
        val jarFile = tempDir.resolve("jars/$name.jar").toFile().apply { parentFile.mkdirs() }

        // 写入插件专属的 config.yml 以及一个独有的软依赖类字节码
        val internalClass = softDepClassName.replace('.', '/')
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalClass, null, "java/lang/Object", null)
        cw.visitEnd()

        JarOutputStream(FileOutputStream(jarFile)).use { out ->
            out.putNextEntry(JarEntry("config.yml"))
            out.write(configContent.toByteArray(StandardCharsets.UTF_8))
            out.closeEntry()
            out.putNextEntry(JarEntry("$internalClass.class"))
            out.write(cw.toByteArray())
            out.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(jarFile, "META-INF/taboolib/index")

        val cl = URLClassLoader(arrayOf(jarFile.toURI().toURL()), javaClass.classLoader)
        val logs = CopyOnWriteArrayList<String>()
        val logger = Logger.getLogger("Plugin-$name-${System.nanoTime()}").apply {
            useParentHandlers = false
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) {
                    logs.add(record.message)
                }
                override fun flush() {}
                override fun close() {}
            })
        }
        val desc = PluginDescriptionFile(name, version, "fake.$name.Main")
        val enabledFlag = AtomicBoolean(true)
        val nativePlugin = Proxy.newProxyInstance(
            Plugin::class.java.classLoader,
            arrayOf(Plugin::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getName" -> name
                "getDescription" -> desc
                "getDataFolder" -> dataFolder
                "getLogger" -> logger
                "isEnabled" -> enabledFlag.get()
                "getResource" -> cl.getResourceAsStream(args[0] as String)
                "toString" -> "FakeNativePlugin($name)"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                else -> null
            }
        } as Plugin

        return PluginFixture(name, version, dataFolder, jarFile, cl, logs, nativePlugin)
    }

    @Test
    fun testTwoPluginsSharePlatformServicesAndCleanUnloadWithGc() {
        scheduledTasks.clear()
        registeredPlugins.clear()
        HandlerList.unregisterAll()
        mockCommandMap.known().clear()

        // 用独立栈帧构建并卸载插件 A，以便验证 A 卸载后其 Plugin 与 ClassLoader 可被 GC 回收
        val betaFixture = createPluginFixture("BetaPlugin", "2.0.0", "owner: beta\n", "beta.SoftDepApi")
        registeredPlugins.add(betaFixture.nativePlugin)
        val sessionB = BukkitRuntime.createSession(
            nativePlugin = betaFixture.nativePlugin,
            dataFolder = betaFixture.dataFolder,
            jarFile = betaFixture.jarFile,
            pluginClassLoader = betaFixture.classLoader
        )
        val betaDisableCount = AtomicInteger(0)
        sessionB.bindTabooPlugin(object : TabooPlugin() {
            override fun onDisable() {
                betaDisableCount.incrementAndGet()
            }
        })
        sessionB.lifeCycle(LifeCycle.ENABLE)

        val alphaTaskObservedPlugin = CopyOnWriteArrayList<String>()
        val betaTaskObservedPlugin = CopyOnWriteArrayList<String>()
        val alphaEvents = CopyOnWriteArrayList<String>()
        val betaEvents = CopyOnWriteArrayList<String>()
        val betaCmdObserved = CopyOnWriteArrayList<String>()

        // 启动 A、并发交互验证，然后彻底卸载 A 并返回弱引用检查 GC
        val (weakPluginA, weakLoaderA, alphaDisableCalls, alphaLifecycleDisableCalls) = runAlphaAndUnload(
            sessionB = sessionB,
            betaFixture = betaFixture,
            alphaTaskObservedPlugin = alphaTaskObservedPlugin,
            betaTaskObservedPlugin = betaTaskObservedPlugin,
            alphaEvents = alphaEvents,
            betaEvents = betaEvents,
            betaCmdObserved = betaCmdObserved
        )

        // 1. 断言 A 的 onDisable 与 LifeCycle.DISABLE 均已精准触发
        assertEquals(1, alphaDisableCalls)
        assertEquals(1, alphaLifecycleDisableCalls)
        assertEquals(0, betaDisableCount.get())

        // 2. 断言 A 卸载后，再次派发事件仅 B 收到，A 不再触发
        fireEvent(TestBukkitEvent("after-unload"))
        assertEquals(listOf("AlphaPlugin:before-unload"), alphaEvents)
        assertEquals(listOf("BetaPlugin:before-unload", "BetaPlugin:after-unload"), betaEvents)

        // 3. 断言 A 卸载后，A 的命令和命名空间键已清理，而 B 覆盖的同名 sharedcmd 与 betaonly 完好无损
        assertNull(mockCommandMap.known()["alphaonly"])
        assertNull(mockCommandMap.known()["alphaplugin:alphaonly"])
        assertNull(mockCommandMap.known()["alphaplugin:sharedcmd"])
        val sharedCmdAfter = mockCommandMap.known()["sharedcmd"] as? PluginCommand
        assertNotNull(sharedCmdAfter, "BetaPlugin 覆盖注册的 sharedcmd 不得被 AlphaPlugin 卸载误删")
        assertSame(betaFixture.nativePlugin, sharedCmdAfter!!.plugin)
        assertNotNull(mockCommandMap.known()["betaonly"])
        assertNotNull(mockCommandMap.known()["betaplugin:betaonly"])

        // 触发 B 的 sharedcmd 命令执行，验证 ScopedContext 传播依然正常
        val fakeSender = Proxy.newProxyInstance(
            CommandSender::class.java.classLoader,
            arrayOf(CommandSender::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getName" -> "CONSOLE"
                "hasPermission", "isPermissionSet", "isOp" -> true
                else -> null
            }
        } as CommandSender
        sharedCmdAfter.execute(fakeSender, "sharedcmd", arrayOf("ping"))
        assertEquals(listOf("BetaPlugin:sharedcmd"), betaCmdObserved)

        // 4. 断言 A 提交的任务已全部取消，B 的任务仍未取消（不在当前栈帧保留对 AlphaPlugin 的局部变量引用）
        assertTrue(scheduledTasks.any { it.owner.name == "AlphaPlugin" })
        assertTrue(scheduledTasks.filter { it.owner.name == "AlphaPlugin" }.all { it.cancelled.get() }, "AlphaPlugin 的全部定时任务必须在卸载时 cancel")
        assertTrue(scheduledTasks.any { it.owner.name == "BetaPlugin" })
        assertTrue(scheduledTasks.filter { it.owner.name == "BetaPlugin" }.none { it.cancelled.get() }, "BetaPlugin 的定时任务不得被 AlphaPlugin 卸载影响")

        // 5. 断言 A 的原生 Plugin 与 ClassLoader 已从所有共享注册表/HandlerList/CommandMap 中断链，可被 GC 回收
        scheduledTasks.removeIf { it.owner.name == "AlphaPlugin" }
        registeredPlugins.removeIf { it.name == "AlphaPlugin" }
        var pluginCollected = false
        var loaderCollected = false
        for (i in 0 until 40) {
            System.gc()
            if (weakPluginA.get() == null) pluginCollected = true
            if (weakLoaderA.get() == null) loaderCollected = true
            if (pluginCollected && loaderCollected) break
            Thread.sleep(25)
        }
        assertTrue(pluginCollected, "卸载后 AlphaPlugin 原生实例必须可被 GC 回收")
        assertTrue(loaderCollected, "卸载后 AlphaPlugin 的 PluginClassLoader 必须可被 GC 回收")

        // 清理 B
        sessionB.lifeCycle(LifeCycle.DISABLE)
        assertEquals(1, betaDisableCount.get())
        assertTrue(sessionB.context.isClosed)
        assertNull(mockCommandMap.known()["sharedcmd"])
        assertNull(mockCommandMap.known()["betaonly"])
        betaFixture.classLoader.close()
    }

    private data class AlphaRunResult(
        val weakPluginA: WeakReference<Plugin>,
        val weakLoaderA: WeakReference<ClassLoader>,
        val disableCalls: Int,
        val lifecycleDisableCalls: Int,
    )

    private fun runAlphaAndUnload(
        sessionB: BukkitRuntime.BukkitSession,
        betaFixture: PluginFixture,
        alphaTaskObservedPlugin: CopyOnWriteArrayList<String>,
        betaTaskObservedPlugin: CopyOnWriteArrayList<String>,
        alphaEvents: CopyOnWriteArrayList<String>,
        betaEvents: CopyOnWriteArrayList<String>,
        betaCmdObserved: CopyOnWriteArrayList<String>,
    ): AlphaRunResult {
        val alphaFixture = createPluginFixture("AlphaPlugin", "1.0.0", "owner: alpha\n", "alpha.SoftDepApi")
        registeredPlugins.add(alphaFixture.nativePlugin)
        val sessionA = BukkitRuntime.createSession(
            nativePlugin = alphaFixture.nativePlugin,
            dataFolder = alphaFixture.dataFolder,
            jarFile = alphaFixture.jarFile,
            pluginClassLoader = alphaFixture.classLoader
        )
        val disableCalls = AtomicInteger(0)
        val lifecycleDisableCalls = AtomicInteger(0)
        sessionA.bindTabooPlugin(object : TabooPlugin() {
            override fun onDisable() {
                disableCalls.incrementAndGet()
            }
        })
        registerLifeCycleTask(LifeCycle.DISABLE, 0, Runnable {
            lifecycleDisableCalls.incrementAndGet()
        }, sessionA.context)
        sessionA.lifeCycle(LifeCycle.ENABLE)

        val ctxA = sessionA.context
        val ctxB = sessionB.context

        // A & B 元数据、日志、资源释放彻底隔离（共享同一套 BukkitIO 类）
        assertEquals("AlphaPlugin", getPluginId(ctxA))
        assertEquals("BetaPlugin", getPluginId(ctxB))
        assertEquals("1.0.0", getPluginVersion(ctxA))
        assertEquals("2.0.0", getPluginVersion(ctxB))
        assertEquals(alphaFixture.dataFolder, getDataFolder(ctxA))
        assertEquals(betaFixture.dataFolder, getDataFolder(ctxB))

        info("hello-alpha", ctx = ctxA)
        info("hello-beta", ctx = ctxB)
        assertEquals(listOf("hello-alpha"), alphaFixture.logs)
        assertEquals(listOf("hello-beta"), betaFixture.logs)

        val alphaCfg = releaseResourceFile("config.yml", replace = true, ctx = ctxA)
        val betaCfg = releaseResourceFile("config.yml", replace = true, ctx = ctxB)
        assertEquals("owner: alpha\n", alphaCfg.readText())
        assertEquals("owner: beta\n", betaCfg.readText())

        // 验证 L2 共享核通过 TabooLib.getClass 能正确解析各自插件的软依赖类且互不泄漏
        val softA = ScopedContext.callWith(ctxA) { TabooLib.getClass("alpha.SoftDepApi", false) }
        assertSame(alphaFixture.classLoader, softA.classLoader)
        assertThrows(ClassNotFoundException::class.java) {
            ScopedContext.callWith(ctxB) { TabooLib.getClass("alpha.SoftDepApi", false) }
        }
        val softB = ScopedContext.callWith(ctxB) { TabooLib.getClass("beta.SoftDepApi", false) }
        assertSame(betaFixture.classLoader, softB.classLoader)

        // 两个插件各自提交定时任务，在全新脱栈后台线程执行并验证无参 pluginId / getDataFolder() 自动传播上下文
        submit(async = true, delay = 1, period = 20, executor = {
            alphaTaskObservedPlugin.add("$pluginId:${getDataFolder().name}")
        }, ctx = ctxA)
        submit(async = true, delay = 1, period = 20, executor = {
            betaTaskObservedPlugin.add("$pluginId:${getDataFolder().name}")
        }, ctx = ctxB)

        val latch = CountDownLatch(2)
        val alphaRec = scheduledTasks.last { it.owner === alphaFixture.nativePlugin }
        val betaRec = scheduledTasks.last { it.owner === betaFixture.nativePlugin }
        Thread({
            alphaRec.runnable.run()
            latch.countDown()
        }, "Detached-Scheduler-A").start()
        Thread({
            betaRec.runnable.run()
            latch.countDown()
        }, "Detached-Scheduler-B").start()
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("AlphaPlugin:AlphaPlugin"), alphaTaskObservedPlugin)
        assertEquals(listOf("BetaPlugin:BetaPlugin"), betaTaskObservedPlugin)

        // 注册监听器并派发事件
        registerBukkitListener(TestBukkitEvent::class.java, EventPriority.NORMAL, false, { e ->
            alphaEvents.add("$pluginId:${e.payload}")
        }, ctxA)
        registerBukkitListener(TestBukkitEvent::class.java, EventPriority.NORMAL, false, { e ->
            betaEvents.add("$pluginId:${e.payload}")
        }, ctxB)
        fireEvent(TestBukkitEvent("before-unload"))
        assertEquals(listOf("AlphaPlugin:before-unload"), alphaEvents)
        assertEquals(listOf("BetaPlugin:before-unload"), betaEvents)

        // 注册命令：alphaonly、sharedcmd（A 先注册），betaonly、sharedcmd（B 后覆盖注册）
        registerTestCommand("alphaonly", ctxA) { }
        registerTestCommand("sharedcmd", ctxA) { }
        registerTestCommand("betaonly", ctxB) { }
        registerTestCommand("sharedcmd", ctxB) { label ->
            betaCmdObserved.add("$pluginId:$label")
        }

        assertNotNull(mockCommandMap.known()["alphaonly"])
        assertNotNull(mockCommandMap.known()["alphaplugin:alphaonly"])
        assertNotNull(mockCommandMap.known()["alphaplugin:sharedcmd"])
        assertSame(betaFixture.nativePlugin, (mockCommandMap.known()["sharedcmd"] as PluginCommand).plugin)

        val weakPluginA = WeakReference(alphaFixture.nativePlugin)
        val weakLoaderA = WeakReference<ClassLoader>(alphaFixture.classLoader)

        // 卸载插件 A
        sessionA.lifeCycle(LifeCycle.DISABLE)
        assertTrue(ctxA.isClosed)
        assertNull(ctxA.nativePlugin)
        assertNull(ctxA.pluginClassLoader)
        alphaFixture.classLoader.close()

        return AlphaRunResult(weakPluginA, weakLoaderA, disableCalls.get(), lifecycleDisableCalls.get())
    }

    private fun registerTestCommand(name: String, ctx: PluginContext, onExecute: (String) -> Unit) {
        val structure = CommandStructure(
            name = name,
            aliases = emptyList(),
            description = name,
            usage = "/$name",
            permission = "",
            permissionMessage = "",
            permissionDefault = PermissionDefault.TRUE,
            permissionChildren = emptyMap(),
            newParser = false
        )
        val executor = object : CommandExecutor {
            override fun execute(sender: taboolib.common.platform.ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): Boolean {
                onExecute(name)
                return true
            }
        }
        val completer = object : CommandCompleter {
            override fun execute(sender: taboolib.common.platform.ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): List<String>? {
                return emptyList()
            }
        }
        registerCommand(structure, executor, completer, {}, ctx)
    }

    private fun fireEvent(event: Event) {
        for (rl in event.handlers.registeredListeners) {
            rl.callEvent(event)
        }
    }

    /**
     * 供 ASM 动态生成独立 PluginClassLoader 内的 *.taboolib.platform.BukkitPlugin 子类使用。
     */
    open class DelegatingTestPlugin(private val delegate: Plugin) : Plugin by delegate

    /**
     * 由真实 kotlinc 编译的调用样例：内部在 if/else 分支中调用带默认参数的 inline fun submit(async = true, delay = 5) {}
     * 与回调内 inline val pluginId，kotlinc 自动在调用点展开 MethodHandles.lookup().lookupClass() -> TabooLib.contextOf(...)，
     * 无需任何 ASM 织入或 TabooContextAnchor。
     */
    object RealKotlinSubmitCaller {
        @JvmStatic
        fun scheduleIf(enabled: Boolean, sink: MutableList<String>): Boolean {
            if (enabled) {
                submit(async = true, delay = 5) {
                    sink.add("$pluginId:inline-default")
                }
                return true
            }
            return false
        }
    }

    @Test
    fun testRealKotlinInlineSubmitDefaultOnDetachedThread() {
        scheduledTasks.clear()
        registeredPlugins.clear()
        onScheduleHook.set(null)

        val alphaFixture = createPluginFixture("AlphaKotlinDefault", "1.0.0", "owner: alpha\n", "alpha.DefaultApi")
        registeredPlugins.add(alphaFixture.nativePlugin)

        val callerInternal = RealKotlinSubmitCaller::class.java.name.replace('.', '/')
        val rawCallerBytes = RealKotlinSubmitCaller::class.java.classLoader
            .getResourceAsStream("$callerInternal.class")!!
            .readBytes()
        val lambdaInternal = "${callerInternal}\$scheduleIf\$1"
        val rawLambdaBytes = RealKotlinSubmitCaller::class.java.classLoader
            .getResourceAsStream("$lambdaInternal.class")!!
            .readBytes()

        val rawJar = tempDir.resolve("real-kotlin-inline-default.jar").toFile()
        JarOutputStream(FileOutputStream(rawJar)).use { out ->
            out.putNextEntry(JarEntry("$callerInternal.class"))
            out.write(rawCallerBytes)
            out.closeEntry()
            out.putNextEntry(JarEntry("$lambdaInternal.class"))
            out.write(rawLambdaBytes)
            out.closeEntry()
        }

        // 将未改写的真实 kotlinc 产物放入独立 child-first URLClassLoader（模拟真实插件 PluginClassLoader）
        val childFirstLoader = object : URLClassLoader(arrayOf(rawJar.toURI().toURL()), javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                synchronized(getClassLoadingLock(name)) {
                    var c = findLoadedClass(name)
                    if (c == null && name.startsWith(RealKotlinSubmitCaller::class.java.name)) {
                        c = findClass(name)
                    }
                    if (c == null) {
                        c = parent.loadClass(name)
                    }
                    if (resolve) resolveClass(c)
                    return c
                }
            }
        }

        val sessionA = BukkitRuntime.createSession(
            nativePlugin = alphaFixture.nativePlugin,
            dataFolder = alphaFixture.dataFolder,
            jarFile = alphaFixture.jarFile,
            pluginClassLoader = childFirstLoader
        )
        sessionA.lifeCycle(LifeCycle.ENABLE)

        try {
            val callerCls = childFirstLoader.loadClass(RealKotlinSubmitCaller::class.java.name)
            val method = callerCls.getMethod("scheduleIf", Boolean::class.javaPrimitiveType, MutableList::class.java)

            val sink = CopyOnWriteArrayList<String>()
            val errRef = AtomicReference<Throwable?>(null)
            val done = CountDownLatch(1)
            // 在完全脱栈、零 ScopedContext 的独立线程中分别执行 true/false 两条分支，验证真实 kotlinc inline 展开 + ClassValue 精准路由
            Thread({
                try {
                    assertEquals(false, method.invoke(null, false, sink))
                    assertEquals(true, method.invoke(null, true, sink))
                } catch (t: Throwable) {
                    errRef.set(t)
                } finally {
                    done.countDown()
                }
            }, "Detached-RealKotlinInline").start()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            errRef.get()?.let { throw AssertionError("真实 kotlinc inline submit 执行失败", it) }

            val rec = scheduledTasks.single { it.owner === alphaFixture.nativePlugin }
            assertTrue(rec.async, "submit(async = true, delay = 5) 显式参数 async=true 必须保留")
            // 回调本身同样在完全脱栈线程中执行，验证 lambda 内 inline val pluginId 也通过 ClassValue O(1) 命中
            val cbDone = CountDownLatch(1)
            val cbErr = AtomicReference<Throwable?>(null)
            Thread({
                try {
                    rec.runnable.run()
                } catch (t: Throwable) {
                    cbErr.set(t)
                } finally {
                    cbDone.countDown()
                }
            }, "Detached-RealKotlinInlineCallback").start()
            assertTrue(cbDone.await(5, TimeUnit.SECONDS))
            cbErr.get()?.let { throw AssertionError("脱栈回调内 inline val pluginId 执行失败", it) }
            assertEquals(listOf("AlphaKotlinDefault:inline-default"), sink)

            // 卸载后自动解绑 ClassLoader，再次脱栈调用必须立即 Fail-Fast 抛 MissingPluginContextException
            sessionA.lifeCycle(LifeCycle.DISABLE)
            val afterDisableEx = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
                method.invoke(null, true, sink)
            }
            assertTrue(afterDisableEx.cause is MissingPluginContextException, "Expected MissingPluginContextException, got ${afterDisableEx.cause}")
        } finally {
            if (!sessionA.context.isClosed) {
                sessionA.lifeCycle(LifeCycle.DISABLE)
            }
            childFirstLoader.close()
            alphaFixture.classLoader.close()
        }
    }

    @Test
    fun testTaskCompletionAndHandleReuse() {
        val fixture = createPluginFixture("TaskCompletion", "1.0.0", "k: v\n", "probe.Completion")
        val session = BukkitRuntime.createSession(
            nativePlugin = fixture.nativePlugin,
            dataFolder = fixture.dataFolder,
            jarFile = fixture.jarFile,
            pluginClassLoader = fixture.classLoader
        )
        val ctx = session.context
        val diagnostics = taboolib.common.runtime.RuntimeDiagnostics.of(ctx)
        try {
            session.executor.start()
            var hits = 0
            val iterations = Integer.getInteger("taboolib.taskIterations", 1000)
            repeat(iterations) { submit(now = true, executor = { hits++ }, ctx = ctx) }
            assertEquals(iterations, hits)
            assertEquals(0, diagnostics.taskCount)
            assertThrows(IllegalStateException::class.java) { submit(now = true, executor = { error("injected") }, ctx = ctx) }
            assertEquals(0, diagnostics.taskCount)
            val handles = ArrayList<Any>()
            val handle = submit(period = 1, executor = { handles.add(this) }, ctx = ctx)
            val rec = scheduledTasks.last { it.owner === fixture.nativePlugin }
            repeat(2) { rec.runnable.run() }
            assertSame(handle, handles[0])
            assertSame(handle, handles[1])
            assertEquals(1, diagnostics.taskCount)
            handle.cancel()
            handle.cancel()
            rec.runnable.run()
            assertEquals(2, handles.size)
            assertTrue(rec.cancelled.get())
            assertEquals(0, diagnostics.taskCount)
        } finally {
            session.close()
            fixture.classLoader.close()
        }
    }

    @Test
    fun testRuntimeDiagnosticsAndTaskRollback() {
        val fixture = createPluginFixture("TaskProbe", "1.0.0", "k: v\n", "probe.Task")
        val session = BukkitRuntime.createSession(
            nativePlugin = fixture.nativePlugin,
            dataFolder = fixture.dataFolder,
            jarFile = fixture.jarFile,
            pluginClassLoader = fixture.classLoader
        )
        val ctx = session.context
        val diagnostics = taboolib.common.runtime.RuntimeDiagnostics.of(ctx)
        try {
            assertEquals(0, diagnostics.taskCount)
            val before = diagnostics.listenerCount!!
            registerBukkitListener(TestBukkitEvent::class.java, EventPriority.NORMAL, false, {}, ctx)
            assertEquals(before + 1, diagnostics.listenerCount)
            repeat(3) { submit(delay = 1, executor = {}, ctx = ctx) }
            assertEquals(3, diagnostics.taskCount)
            var attempts = 0
            onScheduleHook.set { if (it === fixture.nativePlugin && ++attempts == 2) error("injected") }
            assertThrows(IllegalStateException::class.java) { session.executor.start() }
            assertEquals(0, diagnostics.taskCount)
            assertTrue(scheduledTasks.single { it.owner === fixture.nativePlugin }.cancelled.get())
        } finally {
            onScheduleHook.set(null)
            session.close()
            fixture.classLoader.close()
        }
        assertEquals(0, diagnostics.listenerCount)
        assertEquals(0, diagnostics.resourceCount)
        assertNull(taboolib.common.runtime.RuntimeDiagnostics.of(ctx).taskCount)
    }

    @Test
    fun testBukkitExecutorSubmitStartCloseConcurrency() {
        scheduledTasks.clear()
        registeredPlugins.clear()
        onScheduleHook.set(null)

        // 场景 1：多线程 submit() 与 start() 并发竞态，绝不允许任何任务丢失
        val workers = 8
        val tasksPerWorker = 20
        val pool = Executors.newFixedThreadPool(workers + 1)
        try {
            for (round in 0 until 15) {
                val fixture = createPluginFixture("RaceStart$round", "1.0.0", "k: v\n", "race.Start$round")
                val session = BukkitRuntime.createSession(
                    nativePlugin = fixture.nativePlugin,
                            dataFolder = fixture.dataFolder,
                    jarFile = fixture.jarFile,
                    pluginClassLoader = fixture.classLoader
                )
                val barrier = CyclicBarrier(workers + 1)
                val futures = ArrayList<java.util.concurrent.Future<*>>()
                for (w in 0 until workers) {
                    futures += pool.submit {
                        barrier.await(5, TimeUnit.SECONDS)
                        for (i in 0 until tasksPerWorker) {
                            submit(async = true, delay = 1, executor = {}, ctx = session.context)
                        }
                    }
                }
                futures += pool.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    session.executor.start()
                }
                futures.forEach { it.get(5, TimeUnit.SECONDS) }

                val scheduledForRound = scheduledTasks.count { it.owner === fixture.nativePlugin }
                assertEquals(
                    workers * tasksPerWorker,
                    scheduledForRound,
                    "第 $round 轮 submit/start 并发竞态丢失任务：预期 ${workers * tasksPerWorker}，实测 $scheduledForRound"
                )
                session.lifeCycle(LifeCycle.DISABLE)
                scheduledTasks.removeIf { it.owner === fixture.nativePlugin }
                fixture.classLoader.close()
            }
        } finally {
            pool.shutdownNow()
        }

        // 场景 2：确定性屏障模拟 submit() 已通过 STARTED 检查并进入 scheduler.runTask 时，并发触发 close()
        val closeFixture = createPluginFixture("RaceClose", "1.0.0", "k: v\n", "race.Close")
        val closeSession = BukkitRuntime.createSession(
            nativePlugin = closeFixture.nativePlugin,
            dataFolder = closeFixture.dataFolder,
            jarFile = closeFixture.jarFile,
            pluginClassLoader = closeFixture.classLoader
        )
        closeSession.lifeCycle(LifeCycle.ENABLE)

        val enteredScheduler = CountDownLatch(1)
        val allowSchedulerFinish = CountDownLatch(1)
        onScheduleHook.set { owner ->
            if (owner === closeFixture.nativePlugin) {
                enteredScheduler.countDown()
                allowSchedulerFinish.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            val submitDone = CountDownLatch(1)
            val submitThread = Thread({
                submit(async = true, delay = 1, period = 20, executor = {}, ctx = closeSession.context)
                submitDone.countDown()
            }, "Concurrent-Submit")
            submitThread.start()
            assertTrue(enteredScheduler.await(5, TimeUnit.SECONDS), "submit 线程应进入 scheduler 调用点")

            // 在 submit 线程刚进入 scheduler 但尚未从 startScheduled 返回时触发 close()
            val closeDone = CountDownLatch(1)
            val closeThread = Thread({
                closeSession.executor.close()
                closeDone.countDown()
            }, "Concurrent-Close")
            closeThread.start()
            // 稍等片刻让 close() 阻塞在 task.scheduleLock 上，再放行 scheduler 完成注册
            Thread.sleep(50)
            allowSchedulerFinish.countDown()

            assertTrue(submitDone.await(5, TimeUnit.SECONDS))
            assertTrue(closeDone.await(5, TimeUnit.SECONDS))

            val tasksForPlugin = scheduledTasks.filter { it.owner === closeFixture.nativePlugin }
            assertEquals(1, tasksForPlugin.size)
            assertTrue(
                tasksForPlugin.all { it.cancelled.get() },
                "并发 close() 完成后，竞态期间调度的任务必须 100% 已被取消"
            )

            // close() 后再 submit 绝不能再向 scheduler 注册任何新任务
            submit(async = true, delay = 1, executor = {}, ctx = closeSession.context)
            assertEquals(1, scheduledTasks.count { it.owner === closeFixture.nativePlugin })
        } finally {
            onScheduleHook.set(null)
            closeSession.lifeCycle(LifeCycle.DISABLE)
            scheduledTasks.removeIf { it.owner === closeFixture.nativePlugin }
            closeFixture.classLoader.close()
        }
    }

    private fun installAlphaPermissionProviderAndUnload(
        sessionB: BukkitRuntime.BukkitSession,
    ): WeakReference<Any> {
        val alphaFixture = createPluginFixture("AlphaPerm", "1.0.0", "k: v\n", "alpha.PermApi")
        val sessionA = BukkitRuntime.createSession(
            nativePlugin = alphaFixture.nativePlugin,
            dataFolder = alphaFixture.dataFolder,
            jarFile = alphaFixture.jarFile,
            pluginClassLoader = alphaFixture.classLoader
        )
        sessionA.lifeCycle(LifeCycle.ENABLE)

        val capturedMarker = Any()
        val weakMarker = WeakReference(capturedMarker)
        ScopedContext.runWith(sessionA.context) {
            BukkitCommand.permissionProvider = { cmd ->
                // 显式捕获插件侧对象，用于验证卸载后不会被静态字段钉死
                capturedMarker.hashCode()
                "custom.alpha.${cmd.name}"
            }
        }

        registerTestCommand("alphapermcmd", sessionA.context) { }
        registerTestCommand("betapermcmd", sessionB.context) { }

        val alphaCmd = mockCommandMap.known()["alphapermcmd"] as PluginCommand
        val betaCmd = mockCommandMap.known()["betapermcmd"] as PluginCommand
        assertEquals("custom.alpha.alphapermcmd", alphaCmd.permission)
        assertEquals("betaperm.command.betapermcmd.use", betaCmd.permission, "A 设置的 permissionProvider 绝不能串扰到插件 B")

        sessionA.lifeCycle(LifeCycle.DISABLE)
        assertNull(BukkitCommand.getCustomPermissionProvider(sessionA.context))
        alphaFixture.classLoader.close()
        return weakMarker
    }

    @Test
    fun testCommandPermissionProviderIsolatedPerPluginAndClearedOnUnload() {
        scheduledTasks.clear()
        registeredPlugins.clear()
        mockCommandMap.known().clear()
        onScheduleHook.set(null)

        val betaFixture = createPluginFixture("BetaPerm", "1.0.0", "k: v\n", "beta.PermApi")
        val sessionB = BukkitRuntime.createSession(
            nativePlugin = betaFixture.nativePlugin,
            dataFolder = betaFixture.dataFolder,
            jarFile = betaFixture.jarFile,
            pluginClassLoader = betaFixture.classLoader
        )
        sessionB.lifeCycle(LifeCycle.ENABLE)

        try {
            val weakMarker = installAlphaPermissionProviderAndUnload(sessionB)

            var collected = false
            for (i in 0 until 40) {
                System.gc()
                if (weakMarker.get() == null) {
                    collected = true
                    break
                }
                Thread.sleep(25)
            }
            assertTrue(collected, "A 卸载后其 permissionProvider 回调闭包不得被静态字段钉住，必须可被 GC 回收")

            // A 卸载后 B 注册新命令仍使用默认规则
            registerTestCommand("betapermcmd2", sessionB.context) { }
            val betaCmd2 = mockCommandMap.known()["betapermcmd2"] as PluginCommand
            assertEquals("betaperm.command.betapermcmd2.use", betaCmd2.permission)
        } finally {
            sessionB.lifeCycle(LifeCycle.DISABLE)
            betaFixture.classLoader.close()
        }
    }

    @Test
    fun testSharedReleasableRunsExactlyOnceEvenWithPlatformFactoryDisableTask() {
        scheduledTasks.clear()
        registeredPlugins.clear()
        mockCommandMap.known().clear()
        onScheduleHook.set(null)

        // 场景 1：同时注册了 PlatformFactory.init() 的 DISABLE 任务 + BukkitRuntime.onDisable()
        val fixture1 = createPluginFixture("ReleaseOnceWithInit", "1.0.0", "k: v\n", "rel.One")
        val session1 = BukkitRuntime.createSession(
            nativePlugin = fixture1.nativePlugin,
            dataFolder = fixture1.dataFolder,
            jarFile = fixture1.jarFile,
            pluginClassLoader = fixture1.classLoader
        )
        val releaseCount1 = AtomicInteger(0)
        PlatformFactory.registerAPI("test.ReleasableOne", object : Releasable {
            override fun release() {
                releaseCount1.incrementAndGet()
            }
        }, session1.context)
        // 调用真实 PlatformFactory.init() 在该上下文登记 DISABLE 生命周期任务
        val initMethod = PlatformFactory::class.java.getDeclaredMethod("init").apply { isAccessible = true }
        ScopedContext.runWith(session1.context) {
            initMethod.invoke(null)
        }
        session1.lifeCycle(LifeCycle.ENABLE)
        session1.lifeCycle(LifeCycle.DISABLE)
        assertEquals(1, releaseCount1.get(), "同时存在 PlatformFactory DISABLE 任务与 BukkitRuntime.onDisable 时，Releasable 必须恰好释放 1 次")
        fixture1.classLoader.close()

        // 场景 2：未调用 PlatformFactory.init() 的纯 Bootstrap 会话，同样必须恰好释放 1 次
        val fixture2 = createPluginFixture("ReleaseOnceNoInit", "1.0.0", "k: v\n", "rel.Two")
        val session2 = BukkitRuntime.createSession(
            nativePlugin = fixture2.nativePlugin,
            dataFolder = fixture2.dataFolder,
            jarFile = fixture2.jarFile,
            pluginClassLoader = fixture2.classLoader
        )
        val releaseCount2 = AtomicInteger(0)
        PlatformFactory.registerAPI("test.ReleasableTwo", object : Releasable {
            override fun release() {
                releaseCount2.incrementAndGet()
            }
        }, session2.context)
        session2.lifeCycle(LifeCycle.ENABLE)
        session2.lifeCycle(LifeCycle.DISABLE)
        assertEquals(1, releaseCount2.get(), "无 PlatformFactory.init() 时，BukkitRuntime.onDisable 仍须释放 Releasable 恰好 1 次")
        fixture2.classLoader.close()
    }

    @Test
    fun testLegacyBukkitPluginOnDisableClosesContext() {
        scheduledTasks.clear()
        registeredPlugins.clear()
        mockCommandMap.known().clear()
        onScheduleHook.set(null)

        val fixture = createPluginFixture("LegacyDisablePlugin", "1.0.0", "k: v\n", "legacy.DisableApi")
        val session = BukkitRuntime.createSession(
            nativePlugin = fixture.nativePlugin,
            dataFolder = fixture.dataFolder,
            jarFile = fixture.jarFile,
            pluginClassLoader = fixture.classLoader
        )
        val pluginDisableCalls = AtomicInteger(0)
        val lifecycleDisableCalls = AtomicInteger(0)
        val customCloseCalls = AtomicInteger(0)
        session.bindTabooPlugin(object : TabooPlugin() {
            override fun onDisable() {
                pluginDisableCalls.incrementAndGet()
            }
        })
        registerLifeCycleTask(LifeCycle.DISABLE, 0, Runnable {
            lifecycleDisableCalls.incrementAndGet()
        }, session.context)
        session.context.registerCloseable(AutoCloseable {
            customCloseCalls.incrementAndGet()
        })
        session.lifeCycle(LifeCycle.ENABLE)
        submit(async = true, delay = 1, period = 20, executor = {}, ctx = session.context)

        // 绕过 JavaPlugin 构造器的私有 PluginClassLoader 校验，直接执行真实 BukkitPlugin.onDisable() 字节码
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        val bukkitPlugin = unsafe.allocateInstance(BukkitPlugin::class.java) as BukkitPlugin
        val bridgeField = BukkitPlugin::class.java.getDeclaredField("bridge").apply { isAccessible = true }
        bridgeField.set(bukkitPlugin, BukkitPlugin.Bridge(session, null))

        try {
            bukkitPlugin.onDisable()

            assertEquals(1, pluginDisableCalls.get(), "传统入口 BukkitPlugin.onDisable 必须触发 Plugin.onDisable()")
            assertEquals(1, lifecycleDisableCalls.get(), "传统入口 BukkitPlugin.onDisable 必须触发 LifeCycle.DISABLE")
            assertEquals(1, customCloseCalls.get(), "传统入口 BukkitPlugin.onDisable 必须关闭已登记在上下文中的 AutoCloseable 资源")
            assertTrue(session.context.isClosed, "传统入口 BukkitPlugin.onDisable 必须关闭其 PluginContext")
            assertNull(session.context.nativePlugin)
            assertNull(session.context.pluginClassLoader)
            val legacyTasks = scheduledTasks.filter { it.owner === fixture.nativePlugin }
            assertEquals(1, legacyTasks.size)
            assertTrue(legacyTasks.all { it.cancelled.get() }, "传统入口卸载关闭上下文后，已调度任务必须 100% 取消")
        } finally {
            scheduledTasks.removeIf { it.owner === fixture.nativePlugin }
            fixture.classLoader.close()
        }
    }

    @Test
    fun testLegacyBinaryClientLinksAgainstBukkitExecutorAbi() {
        scheduledTasks.clear()
        registeredPlugins.clear()
        onScheduleHook.set(null)

        val fixture = createPluginFixture("LegacyAbiPlugin", "1.0.0", "k: v\n", "legacy.AbiApi")
        val session = BukkitRuntime.createSession(
            nativePlugin = fixture.nativePlugin,
            dataFolder = fixture.dataFolder,
            jarFile = fixture.jarFile,
            pluginClassLoader = fixture.classLoader
        )
        session.lifeCycle(LifeCycle.ENABLE)

        // 使用 ASM 生成未重新编译的 6.3.x 旧版二进制客户端：
        // 1. legacy.OldRunningTask extends BukkitExecutor$RunningTask，调用单参 super(PlatformRunnable)
        // 2. legacy.OldExecutorClient 直接调用无参 new BukkitExecutor()、单参 createRunningTask(PlatformRunnable) 以及 new OldRunningTask(PlatformRunnable)
        val runnableDesc = "Ltaboolib/common/platform/service/PlatformExecutor\$PlatformRunnable;"
        val runningTaskInternal = "taboolib/platform/BukkitExecutor\$RunningTask"
        val platformTaskDesc = "Ltaboolib/common/platform/service/PlatformExecutor\$PlatformTask;"

        val subCw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        subCw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "legacy/OldRunningTask", null, runningTaskInternal, null)
        val subCtor = subCw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "($runnableDesc)V", null, null)
        subCtor.visitCode()
        subCtor.visitVarInsn(Opcodes.ALOAD, 0)
        subCtor.visitVarInsn(Opcodes.ALOAD, 1)
        subCtor.visitMethodInsn(Opcodes.INVOKESPECIAL, runningTaskInternal, "<init>", "($runnableDesc)V", false)
        subCtor.visitInsn(Opcodes.RETURN)
        subCtor.visitMaxs(0, 0)
        subCtor.visitEnd()
        // 实现抽象方法：execute(), execute(ZJJ), cancelUnderlying(), platformTask()
        subCw.visitMethod(Opcodes.ACC_PUBLIC, "execute", "()V", null, null).apply {
            visitCode(); visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
        }
        subCw.visitMethod(Opcodes.ACC_PUBLIC, "execute", "(ZJJ)V", null, null).apply {
            visitCode(); visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
        }
        subCw.visitMethod(Opcodes.ACC_PROTECTED, "cancelUnderlying", "()V", null, null).apply {
            visitCode(); visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
        }
        subCw.visitMethod(Opcodes.ACC_PUBLIC, "platformTask", "()$platformTaskDesc", null, null).apply {
            visitCode(); visitInsn(Opcodes.ACONST_NULL); visitInsn(Opcodes.ARETURN); visitMaxs(0, 0); visitEnd()
        }
        subCw.visitEnd()

        val clientCw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        clientCw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "legacy/OldExecutorClient", null, "java/lang/Object", null)
        val invokeMv = clientCw.visitMethod(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
            "verifyLinks",
            "($runnableDesc)Ljava/lang/String;",
            null,
            null
        )
        invokeMv.visitCode()
        // BukkitExecutor exec = new BukkitExecutor();
        invokeMv.visitTypeInsn(Opcodes.NEW, "taboolib/platform/BukkitExecutor")
        invokeMv.visitInsn(Opcodes.DUP)
        invokeMv.visitMethodInsn(Opcodes.INVOKESPECIAL, "taboolib/platform/BukkitExecutor", "<init>", "()V", false)
        invokeMv.visitVarInsn(Opcodes.ASTORE, 1)
        // RunningTask t1 = exec.createRunningTask(runnable);  // 旧版 1 参二进制签名
        invokeMv.visitVarInsn(Opcodes.ALOAD, 1)
        invokeMv.visitVarInsn(Opcodes.ALOAD, 0)
        invokeMv.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL,
            "taboolib/platform/BukkitExecutor",
            "createRunningTask",
            "($runnableDesc)L$runningTaskInternal;",
            false
        )
        invokeMv.visitVarInsn(Opcodes.ASTORE, 2)
        // RunningTask t2 = new OldRunningTask(runnable);  // 旧版 1 参基类构造器签名
        invokeMv.visitTypeInsn(Opcodes.NEW, "legacy/OldRunningTask")
        invokeMv.visitInsn(Opcodes.DUP)
        invokeMv.visitVarInsn(Opcodes.ALOAD, 0)
        invokeMv.visitMethodInsn(Opcodes.INVOKESPECIAL, "legacy/OldRunningTask", "<init>", "($runnableDesc)V", false)
        invokeMv.visitVarInsn(Opcodes.ASTORE, 3)
        // return t1.getClass().getSimpleName() + ":" + t2.getClass().getSimpleName();
        invokeMv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder")
        invokeMv.visitInsn(Opcodes.DUP)
        invokeMv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false)
        invokeMv.visitVarInsn(Opcodes.ALOAD, 2)
        invokeMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object", "getClass", "()Ljava/lang/Class;", false)
        invokeMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getSimpleName", "()Ljava/lang/String;", false)
        invokeMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
        invokeMv.visitLdcInsn(":")
        invokeMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
        invokeMv.visitVarInsn(Opcodes.ALOAD, 3)
        invokeMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object", "getClass", "()Ljava/lang/Class;", false)
        invokeMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getSimpleName", "()Ljava/lang/String;", false)
        invokeMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
        invokeMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false)
        invokeMv.visitInsn(Opcodes.ARETURN)
        invokeMv.visitMaxs(0, 0)
        invokeMv.visitEnd()
        clientCw.visitEnd()

        val legacyJar = tempDir.resolve("legacy-abi-client.jar").toFile()
        JarOutputStream(FileOutputStream(legacyJar)).use { out ->
            out.putNextEntry(JarEntry("legacy/OldRunningTask.class"))
            out.write(subCw.toByteArray())
            out.closeEntry()
            out.putNextEntry(JarEntry("legacy/OldExecutorClient.class"))
            out.write(clientCw.toByteArray())
            out.closeEntry()
        }

        val loader = URLClassLoader(arrayOf(legacyJar.toURI().toURL()), javaClass.classLoader)
        try {
            val clientCls = loader.loadClass("legacy.OldExecutorClient")
            val verifyMethod = clientCls.getMethod("verifyLinks", taboolib.common.platform.service.PlatformExecutor.PlatformRunnable::class.java)
            val runnable = taboolib.common.platform.service.PlatformExecutor.PlatformRunnable(now = false, async = false, delay = 0, period = 0) {}
            val result = ScopedContext.callWith(session.context) {
                verifyMethod.invoke(null, runnable) as String
            }
            assertEquals("BukkitRunningTask:OldRunningTask", result)
        } finally {
            session.lifeCycle(LifeCycle.DISABLE)
            loader.close()
            fixture.classLoader.close()
        }
    }

    @Test
    fun testReleaseResourceFolderIsolatedPerPluginJar() {
        scheduledTasks.clear()
        registeredPlugins.clear()
        onScheduleHook.set(null)

        fun createPluginWithResources(name: String, resources: Map<String, String>): PluginFixture {
            val dataFolder = tempDir.resolve("res-plugins/$name").toFile().apply { mkdirs() }
            val jarFile = tempDir.resolve("res-jars/$name.jar").toFile().apply { parentFile.mkdirs() }
            JarOutputStream(FileOutputStream(jarFile)).use { out ->
                resources.forEach { (path, content) ->
                    out.putNextEntry(JarEntry(path))
                    out.write(content.toByteArray(StandardCharsets.UTF_8))
                    out.closeEntry()
                }
            }
            val cl = URLClassLoader(arrayOf(jarFile.toURI().toURL()), javaClass.classLoader)
            val desc = PluginDescriptionFile(name, "1.0.0", "fake.$name.Main")
            val nativePlugin = Proxy.newProxyInstance(
                Plugin::class.java.classLoader,
                arrayOf(Plugin::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "getName" -> name
                    "getDescription" -> desc
                    "getDataFolder" -> dataFolder
                    "isEnabled" -> true
                    "getResource" -> cl.getResourceAsStream(args[0] as String)
                    else -> null
                }
            } as Plugin
            return PluginFixture(name, "1.0.0", dataFolder, jarFile, cl, CopyOnWriteArrayList(), nativePlugin)
        }

        val alphaFixture = createPluginWithResources(
            "AlphaRes",
            mapOf(
                "lang/common.yml" to "owner: alpha\n",
                "lang/alpha_only.yml" to "only: alpha\n",
                "other/ignore.txt" to "ignore\n"
            )
        )
        val betaFixture = createPluginWithResources(
            "BetaRes",
            mapOf(
                "lang/common.yml" to "owner: beta\n",
                "lang/beta_only.yml" to "only: beta\n",
                "other/ignore.txt" to "ignore\n"
            )
        )
        val sessionA = BukkitRuntime.createSession(
            nativePlugin = alphaFixture.nativePlugin,
            dataFolder = alphaFixture.dataFolder,
            jarFile = alphaFixture.jarFile,
            pluginClassLoader = alphaFixture.classLoader
        )
        val sessionB = BukkitRuntime.createSession(
            nativePlugin = betaFixture.nativePlugin,
            dataFolder = betaFixture.dataFolder,
            jarFile = betaFixture.jarFile,
            pluginClassLoader = betaFixture.classLoader
        )
        try {
            releaseResourceFolder("lang/", replace = true, ctx = sessionA.context)
            releaseResourceFolder("lang/", replace = true, ctx = sessionB.context)

            // A 目录只包含 A 自己的 lang/ 文件，绝不包含 B 的文件
            assertEquals("owner: alpha\n", File(alphaFixture.dataFolder, "lang/common.yml").readText())
            assertEquals("only: alpha\n", File(alphaFixture.dataFolder, "lang/alpha_only.yml").readText())
            assertFalse(File(alphaFixture.dataFolder, "lang/beta_only.yml").exists())
            assertFalse(File(alphaFixture.dataFolder, "other/ignore.txt").exists())

            // B 目录只包含 B 自己的 lang/ 文件，绝不包含 A 的文件
            assertEquals("owner: beta\n", File(betaFixture.dataFolder, "lang/common.yml").readText())
            assertEquals("only: beta\n", File(betaFixture.dataFolder, "lang/beta_only.yml").readText())
            assertFalse(File(betaFixture.dataFolder, "lang/alpha_only.yml").exists())
            assertFalse(File(betaFixture.dataFolder, "other/ignore.txt").exists())

            // replace = false 时不覆盖已有文件
            val customAlpha = File(alphaFixture.dataFolder, "lang/alpha_only.yml")
            customAlpha.writeText("user-edited\n")
            releaseResourceFolder("lang/", replace = false, ctx = sessionA.context)
            assertEquals("user-edited\n", customAlpha.readText())
        } finally {
            sessionA.lifeCycle(LifeCycle.DISABLE)
            sessionB.lifeCycle(LifeCycle.DISABLE)
            alphaFixture.classLoader.close()
            betaFixture.classLoader.close()
        }
    }

    object ConstAuditSink {
        val events = CopyOnWriteArrayList<String>()

        @JvmStatic
        fun record(tag: String) {
            events.add("$tag:$pluginId")
        }
    }

    /**
     * 供 ASM 动态生成冲突的 @Awake PlatformIO 实现，用于验证 PlatformFactory 冷扫描和缓存命中路径均不得覆盖已绑定的上下文服务。
     */
    open class DummyPlatformIO : PlatformIO {
        override val pluginId: String = "dummy"
        override val pluginVersion: String = "0"
        override val isPrimaryThread: Boolean = true
        override fun <T> server(): T = error("unused")
        override fun info(vararg message: Any?) {}
        override fun severe(vararg message: Any?) {}
        override fun warning(vararg message: Any?) {}
        override fun releaseResourceFile(source: String, target: String, replace: Boolean): File = error("unused")
        override fun getJarFile(): File = error("unused")
        override fun getDataFolder(): File = error("unused")
        override fun getPlatformData(): Map<String, Any> = emptyMap()
    }

    @Test
    fun testSharedConstInjectionColdAndCachedIsolationAndServicePreservation() {
        scheduledTasks.clear()
        registeredPlugins.clear()
        ConstAuditSink.events.clear()
        onScheduleHook.set(null)

        val awakeDesc = "Ltaboolib/common/platform/Awake;"
        val lifeCycleDesc = "Ltaboolib/common/LifeCycle;"
        val sinkInternal = ConstAuditSink::class.java.name.replace('.', '/')
        val dummyIoInternal = DummyPlatformIO::class.java.name.replace('.', '/')

        fun generateAwakeHookBytes(classInternal: String, tag: String): ByteArray {
            val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
            cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, classInternal, null, "java/lang/Object", null)
            cw.visitAnnotation(awakeDesc, true).visitEnd()
            val ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
            ctor.visitCode()
            ctor.visitVarInsn(Opcodes.ALOAD, 0)
            ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            ctor.visitInsn(Opcodes.RETURN)
            ctor.visitMaxs(0, 0)
            ctor.visitEnd()

            val m = cw.visitMethod(Opcodes.ACC_PUBLIC, "onConst", "()V", null, null)
            val ann = m.visitAnnotation(awakeDesc, true)
            ann.visitEnum("value", lifeCycleDesc, "CONST")
            ann.visitEnd()
            m.visitCode()
            m.visitLdcInsn(tag)
            m.visitMethodInsn(Opcodes.INVOKESTATIC, sinkInternal, "record", "(Ljava/lang/String;)V", false)
            m.visitInsn(Opcodes.RETURN)
            m.visitMaxs(0, 0)
            m.visitEnd()
            cw.visitEnd()
            return cw.toByteArray()
        }

        fun generateCompetingServiceBytes(classInternal: String): ByteArray {
            val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
            cw.visit(
                Opcodes.V1_8,
                Opcodes.ACC_PUBLIC,
                classInternal,
                null,
                dummyIoInternal,
                arrayOf("taboolib/common/platform/service/PlatformIO")
            )
            cw.visitAnnotation(awakeDesc, true).visitEnd()
            val ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
            ctor.visitCode()
            ctor.visitVarInsn(Opcodes.ALOAD, 0)
            ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, dummyIoInternal, "<init>", "()V", false)
            ctor.visitInsn(Opcodes.RETURN)
            ctor.visitMaxs(0, 0)
            ctor.visitEnd()
            cw.visitEnd()
            return cw.toByteArray()
        }

        fun buildConstPluginJar(
            jarFile: File,
            mainInternal: String,
            hookInternal: String,
            hookTag: String,
            serviceInternal: String,
        ) {
            val baseInternal = DelegatingTestPlugin::class.java.name.replace('.', '/')
            val mainCw = ClassWriter(ClassWriter.COMPUTE_MAXS)
            mainCw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, mainInternal, null, baseInternal, null)
            val mainCtor = mainCw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Lorg/bukkit/plugin/Plugin;)V", null, null)
            mainCtor.visitCode()
            mainCtor.visitVarInsn(Opcodes.ALOAD, 0)
            mainCtor.visitVarInsn(Opcodes.ALOAD, 1)
            mainCtor.visitMethodInsn(Opcodes.INVOKESPECIAL, baseInternal, "<init>", "(Lorg/bukkit/plugin/Plugin;)V", false)
            mainCtor.visitInsn(Opcodes.RETURN)
            mainCtor.visitMaxs(0, 0)
            mainCtor.visitEnd()
            mainCw.visitEnd()

            jarFile.parentFile.mkdirs()
            JarOutputStream(FileOutputStream(jarFile)).use { out ->
                out.putNextEntry(JarEntry("$mainInternal.class"))
                out.write(mainCw.toByteArray())
                out.closeEntry()
                out.putNextEntry(JarEntry("$hookInternal.class"))
                out.write(generateAwakeHookBytes(hookInternal, hookTag))
                out.closeEntry()
                out.putNextEntry(JarEntry("$serviceInternal.class"))
                out.write(generateCompetingServiceBytes(serviceInternal))
                out.closeEntry()
            }
            org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(jarFile, "META-INF/taboolib/index")
        }

        // 模拟真实生产入口：插件主类从各自 JAR 的 URLClassLoader 加载，调用 createSession 时省略 jarFile 与 pluginClassLoader
        fun createDefaultEntrySessionForJar(
            name: String,
            mainClassName: String,
            jarFile: File,
        ): Pair<URLClassLoader, BukkitRuntime.BukkitSession> {
            val dataFolder = tempDir.resolve("const-plugins/$name").toFile().apply { mkdirs() }
            val cl = URLClassLoader(arrayOf(jarFile.toURI().toURL()), javaClass.classLoader)
            val desc = PluginDescriptionFile(name, "1.0.0", mainClassName)
            val delegate = Proxy.newProxyInstance(
                Plugin::class.java.classLoader,
                arrayOf(Plugin::class.java)
            ) { _, method, _ ->
                when (method.name) {
                    "getName" -> name
                    "getDescription" -> desc
                    "getDataFolder" -> dataFolder
                    "isEnabled" -> true
                    else -> null
                }
            } as Plugin
            val pluginClass = cl.loadClass(mainClassName)
            val nativePlugin = pluginClass.getConstructor(Plugin::class.java).newInstance(delegate) as Plugin
            // 显式省略 jarFile 与 pluginClassLoader，验证生产默认参数自动从 CodeSource 解析并校验插件来源
            val session = BukkitRuntime.createSession(
                nativePlugin = nativePlugin,
                    dataFolder = dataFolder
            )
            return cl to session
        }

        val alphaJar = tempDir.resolve("const-jars/AlphaConst.jar").toFile()
        val betaJar = tempDir.resolve("const-jars/BetaConst.jar").toFile()
        buildConstPluginJar(alphaJar, "com/alpha/AlphaMainPlugin", "com/alpha/AlphaAwakeHook", "AlphaHook", "com/alpha/CompetingIO")
        buildConstPluginJar(betaJar, "com/beta/BetaMainPlugin", "com/beta/BetaAwakeHook", "BetaHook", "com/beta/CompetingIO")

        // 验证无法定位插件来源（无文件 CodeSource 且未传 jarFile）时立即失败，绝不静默回退全局扫描
        val unresolvableProxy = Proxy.newProxyInstance(
            Plugin::class.java.classLoader,
            arrayOf(Plugin::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getName" -> "NoCodeSourcePlugin"
                "getDescription" -> PluginDescriptionFile("NoCodeSourcePlugin", "1.0.0", "fake.None")
                "getDataFolder" -> tempDir.resolve("const-plugins/NoCodeSourcePlugin").toFile()
                else -> null
            }
        } as Plugin
        assertThrows(IllegalArgumentException::class.java) {
            BukkitRuntime.createSession(nativePlugin = unresolvableProxy)
        }
        val missingJarCtx = PluginContext(
            "MissingJarCtx",
            "1.0.0",
            tempDir.toFile(),
            null,
            javaClass.classLoader,
            unresolvableProxy
        )
        assertThrows(IllegalStateException::class.java) {
            taboolib.common.io.getRunningClassMap(missingJarCtx)
        }
        missingJarCtx.close()

        val createdCacheNames = ArrayList<String>()
        try {
            // Pass 1：冷扫描路径（省略 jarFile，通过生产默认入口自动解析插件 JAR；先确保对应缓存文件不存在）
            val (clA1, sessionA1) = createDefaultEntrySessionForJar("AlphaConst", "com.alpha.AlphaMainPlugin", alphaJar)
            val (clB1, sessionB1) = createDefaultEntrySessionForJar("BetaConst", "com.beta.BetaMainPlugin", betaJar)
            assertEquals(alphaJar.canonicalFile, sessionA1.context.jarFile?.canonicalFile)
            assertEquals(betaJar.canonicalFile, sessionB1.context.jarFile?.canonicalFile)
            val cacheA = "inject/platform-${BinaryCache.cacheIdFor(sessionA1.context)}"
            val cacheB = "inject/platform-${BinaryCache.cacheIdFor(sessionB1.context)}"
            assertNotEquals(cacheA, cacheB, "不同插件必须使用独立的 PlatformFactory 注入缓存键")
            createdCacheNames += listOf(cacheA, cacheB)
            BinaryCache.drop(cacheA)
            BinaryCache.drop(cacheB)
            val cacheFileA = BinaryCache.getCacheFile().resolve("binary/$cacheA.cache")
            val cacheFileB = BinaryCache.getCacheFile().resolve("binary/$cacheB.cache")
            assertFalse(cacheFileA.exists())
            assertFalse(cacheFileB.exists())

            try {
                sessionA1.lifeCycle(LifeCycle.CONST)
                sessionB1.lifeCycle(LifeCycle.CONST)

                assertEquals(
                    listOf("AlphaHook:AlphaConst", "BetaHook:BetaConst"),
                    ConstAuditSink.events,
                    "冷扫描 CONST：每个插件的 @Awake 类必须只在所属插件执行恰好 1 次"
                )
                assertTrue(TabooLib.getAwakenedClasses(sessionA1.context).containsKey("com.alpha.AlphaAwakeHook"))
                assertFalse(TabooLib.getAwakenedClasses(sessionA1.context).containsKey("com.beta.BetaAwakeHook"))
                assertTrue(TabooLib.getAwakenedClasses(sessionB1.context).containsKey("com.beta.BetaAwakeHook"))
                assertFalse(TabooLib.getAwakenedClasses(sessionB1.context).containsKey("com.alpha.AlphaAwakeHook"))
                assertSame(
                    sessionA1.io,
                    PlatformFactory.getService<PlatformIO>(sessionA1.context),
                    "冷扫描 CONST 不得用无参 PlatformService 覆盖会话已绑定的上下文服务"
                )
                assertSame(
                    sessionB1.io,
                    PlatformFactory.getService<PlatformIO>(sessionB1.context),
                    "CONST 不得用无参 PlatformService 覆盖会话已绑定的上下文服务"
                )
                assertFalse(cacheFileA.exists(), "编译期 ClassIndex 模式不再写入 PlatformFactory BinaryCache")
                assertFalse(cacheFileB.exists(), "编译期 ClassIndex 模式不再写入 PlatformFactory BinaryCache")
            } finally {
                sessionA1.lifeCycle(LifeCycle.DISABLE)
                sessionB1.lifeCycle(LifeCycle.DISABLE)
                clA1.close()
                clB1.close()
            }

            // Pass 2：再次挂载新会话，同样直接走编译期 ClassIndex 路径，隔离与服务保留一致
            ConstAuditSink.events.clear()
            val (clA2, sessionA2) = createDefaultEntrySessionForJar("AlphaConst", "com.alpha.AlphaMainPlugin", alphaJar)
            val (clB2, sessionB2) = createDefaultEntrySessionForJar("BetaConst", "com.beta.BetaMainPlugin", betaJar)
            assertEquals(alphaJar.canonicalFile, sessionA2.context.jarFile?.canonicalFile)
            assertEquals(betaJar.canonicalFile, sessionB2.context.jarFile?.canonicalFile)
            try {
                sessionA2.lifeCycle(LifeCycle.CONST)
                sessionB2.lifeCycle(LifeCycle.CONST)

                assertEquals(
                    listOf("AlphaHook:AlphaConst", "BetaHook:BetaConst"),
                    ConstAuditSink.events,
                    "缓存命中 CONST：每个插件的 @Awake 类必须只在所属插件执行恰好 1 次"
                )
                assertTrue(TabooLib.getAwakenedClasses(sessionA2.context).containsKey("com.alpha.AlphaAwakeHook"))
                assertFalse(TabooLib.getAwakenedClasses(sessionA2.context).containsKey("com.beta.BetaAwakeHook"))
                assertTrue(TabooLib.getAwakenedClasses(sessionB2.context).containsKey("com.beta.BetaAwakeHook"))
                assertFalse(TabooLib.getAwakenedClasses(sessionB2.context).containsKey("com.alpha.AlphaAwakeHook"))
                assertSame(
                    sessionA2.io,
                    PlatformFactory.getService<PlatformIO>(sessionA2.context),
                    "缓存命中 CONST 不得用无参 PlatformService 覆盖会话已绑定的上下文服务"
                )
                assertSame(
                    sessionB2.io,
                    PlatformFactory.getService<PlatformIO>(sessionB2.context),
                    "缓存命中 CONST 不得用无参 PlatformService 覆盖会话已绑定的上下文服务"
                )
            } finally {
                sessionA2.lifeCycle(LifeCycle.DISABLE)
                sessionB2.lifeCycle(LifeCycle.DISABLE)
                clA2.close()
                clB2.close()
            }
        } finally {
            createdCacheNames.forEach { BinaryCache.drop(it) }
            // 清理 ProjectScanner 为测试临时 JAR 写入的二进制缓存
            BinaryCache.drop("${alphaJar.nameWithoutExtension}-${alphaJar.absolutePath.digest().take(8)}")
            BinaryCache.drop("${betaJar.nameWithoutExtension}-${betaJar.absolutePath.digest().take(8)}")
        }
    }

    @Test
    fun testListenerAndCommandRegisterCloseConcurrency() {
        scheduledTasks.clear()
        registeredPlugins.clear()
        HandlerList.unregisterAll()
        mockCommandMap.known().clear()
        onScheduleHook.set(null)
        onRegisterEventHook.set(null)
        onCommandPutHook.set(null)

        // ===== 1. BukkitListener 注册 vs 关闭竞态 =====
        // 路径 A：屏障暂停在 registerEvent 已发布至 HandlerList 后、本地登记前 -> 此时触发 close() -> 必须自动回滚
        val listenerFixtureA = createPluginFixture("ListenerRaceA", "1.0.0", "k: v\n", "race.ListenerA")
        val listenerSessionA = BukkitRuntime.createSession(
            nativePlugin = listenerFixtureA.nativePlugin,
            dataFolder = listenerFixtureA.dataFolder,
            jarFile = listenerFixtureA.jarFile,
            pluginClassLoader = listenerFixtureA.classLoader
        )
        listenerSessionA.lifeCycle(LifeCycle.ENABLE)

        val listenerPublished = CountDownLatch(1)
        val allowListenerCommit = CountDownLatch(1)
        val listenerFiredA = AtomicInteger(0)
        onRegisterEventHook.set { owner ->
            if (owner === listenerFixtureA.nativePlugin) {
                listenerPublished.countDown()
                allowListenerCommit.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            val regDone = CountDownLatch(1)
            Thread({
                registerBukkitListener(TestBukkitEvent::class.java, EventPriority.NORMAL, false, {
                    listenerFiredA.incrementAndGet()
                }, listenerSessionA.context)
                regDone.countDown()
            }, "Concurrent-RegisterListener").start()

            assertTrue(listenerPublished.await(5, TimeUnit.SECONDS), "监听器线程应暂停在发布后、登记前")
            // 在发布与登记的间隙关闭上下文与监听器
            listenerSessionA.lifeCycle(LifeCycle.DISABLE)
            // 即使在回滚窗口内派发事件，已关闭插件的回调也不得执行
            fireEvent(TestBukkitEvent("during-rollback"))
            assertEquals(0, listenerFiredA.get())

            allowListenerCommit.countDown()
            assertTrue(regDone.await(5, TimeUnit.SECONDS))

            // 回滚完成后 HandlerList 中不得残留该插件的任何监听器
            assertTrue(
                TestBukkitEvent.getHandlerList().registeredListeners.none { it.plugin === listenerFixtureA.nativePlugin },
                "发布后竞态 close() 必须回滚已注册的 Bukkit 监听器"
            )
            fireEvent(TestBukkitEvent("after-rollback"))
            assertEquals(0, listenerFiredA.get())

            // close() 后直接调用已关闭的 BukkitListener 注册必须被拒绝，不得进入 HandlerList
            onRegisterEventHook.set(null)
            listenerSessionA.listener.registerListener(TestBukkitEvent::class.java, EventPriority.NORMAL, false) {
                listenerFiredA.incrementAndGet()
            }
            assertTrue(TestBukkitEvent.getHandlerList().registeredListeners.none { it.plugin === listenerFixtureA.nativePlugin })
        } finally {
            onRegisterEventHook.set(null)
            listenerFixtureA.classLoader.close()
        }

        // 路径 B：注册先完成、再触发 close() -> close() 必须移除监听器
        val listenerFixtureB = createPluginFixture("ListenerRaceB", "1.0.0", "k: v\n", "race.ListenerB")
        val listenerSessionB = BukkitRuntime.createSession(
            nativePlugin = listenerFixtureB.nativePlugin,
            dataFolder = listenerFixtureB.dataFolder,
            jarFile = listenerFixtureB.jarFile,
            pluginClassLoader = listenerFixtureB.classLoader
        )
        listenerSessionB.lifeCycle(LifeCycle.ENABLE)
        val listenerFiredB = AtomicInteger(0)
        try {
            registerBukkitListener(TestBukkitEvent::class.java, EventPriority.NORMAL, false, {
                listenerFiredB.incrementAndGet()
            }, listenerSessionB.context)
            fireEvent(TestBukkitEvent("before-close"))
            assertEquals(1, listenerFiredB.get())

            listenerSessionB.lifeCycle(LifeCycle.DISABLE)
            assertTrue(TestBukkitEvent.getHandlerList().registeredListeners.none { it.plugin === listenerFixtureB.nativePlugin })
            fireEvent(TestBukkitEvent("after-close"))
            assertEquals(1, listenerFiredB.get())
        } finally {
            listenerFixtureB.classLoader.close()
        }

        // ===== 2. BukkitCommand 注册 vs 关闭竞态 =====
        // 路径 A：屏障暂停在 knownCommands 已发布命令后、本地登记前 -> 此时触发 close() -> 必须自动回滚
        val cmdFixtureA = createPluginFixture("CmdRaceA", "1.0.0", "k: v\n", "race.CmdA")
        val cmdSessionA = BukkitRuntime.createSession(
            nativePlugin = cmdFixtureA.nativePlugin,
            dataFolder = cmdFixtureA.dataFolder,
            jarFile = cmdFixtureA.jarFile,
            pluginClassLoader = cmdFixtureA.classLoader
        )
        cmdSessionA.lifeCycle(LifeCycle.ENABLE)

        val cmdPublished = CountDownLatch(1)
        val allowCmdCommit = CountDownLatch(1)
        onCommandPutHook.set { keyName, _ ->
            if (keyName == "racecmd") {
                cmdPublished.countDown()
                allowCmdCommit.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            val regCmdDone = CountDownLatch(1)
            Thread({
                registerTestCommand("racecmd", cmdSessionA.context) { }
                regCmdDone.countDown()
            }, "Concurrent-RegisterCommand").start()

            assertTrue(cmdPublished.await(5, TimeUnit.SECONDS), "命令注册线程应暂停在发布到 knownCommands 后、本地登记前")
            cmdSessionA.lifeCycle(LifeCycle.DISABLE)
            allowCmdCommit.countDown()
            assertTrue(regCmdDone.await(5, TimeUnit.SECONDS))

            assertNull(mockCommandMap.known()["racecmd"], "发布后竞态 close() 必须回滚主命令名")
            assertNull(mockCommandMap.known()["cmdracea:racecmd"], "发布后竞态 close() 必须回滚命名空间命令键")

            // close() 后直接调用已关闭的 BukkitCommand 注册必须被拒绝
            onCommandPutHook.set(null)
            val afterStructure = CommandStructure(
                name = "afterclosecmd",
                aliases = emptyList(),
                description = "afterclosecmd",
                usage = "/afterclosecmd",
                permission = "",
                permissionMessage = "",
                permissionDefault = PermissionDefault.TRUE,
                permissionChildren = emptyMap(),
                newParser = false
            )
            cmdSessionA.command.registerCommand(
                afterStructure,
                object : CommandExecutor {
                    override fun execute(sender: taboolib.common.platform.ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>) = true
                },
                object : CommandCompleter {
                    override fun execute(sender: taboolib.common.platform.ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>) = emptyList<String>()
                }
            ) {}
            assertNull(mockCommandMap.known()["afterclosecmd"])
            assertNull(mockCommandMap.known()["cmdracea:afterclosecmd"])
        } finally {
            onCommandPutHook.set(null)
            cmdFixtureA.classLoader.close()
        }

        // 路径 B：命令注册先完成、再触发 close() -> close() 必须移除命令
        val cmdFixtureB = createPluginFixture("CmdRaceB", "1.0.0", "k: v\n", "race.CmdB")
        val cmdSessionB = BukkitRuntime.createSession(
            nativePlugin = cmdFixtureB.nativePlugin,
            dataFolder = cmdFixtureB.dataFolder,
            jarFile = cmdFixtureB.jarFile,
            pluginClassLoader = cmdFixtureB.classLoader
        )
        cmdSessionB.lifeCycle(LifeCycle.ENABLE)
        try {
            registerTestCommand("racecmd2", cmdSessionB.context) { }
            assertNotNull(mockCommandMap.known()["racecmd2"])
            assertNotNull(mockCommandMap.known()["cmdraceb:racecmd2"])

            cmdSessionB.lifeCycle(LifeCycle.DISABLE)
            assertNull(mockCommandMap.known()["racecmd2"])
            assertNull(mockCommandMap.known()["cmdraceb:racecmd2"])
        } finally {
            cmdFixtureB.classLoader.close()
        }
    }

    @Test
    fun testKernelHostIsElectedFromEnabledPluginsOnly() {
        KernelHooks.resetForTesting()
        registeredPlugins.clear()
        val alpha = createPluginFixture("KernelAlpha", "1.0.0", "owner: alpha\n", "kalpha.Marker")
        val beta = createPluginFixture("KernelBeta", "1.0.0", "owner: beta\n", "kbeta.Marker")
        registeredPlugins.add(alpha.nativePlugin)
        registeredPlugins.add(beta.nativePlugin)
        val sessionA = BukkitRuntime.createSession(
            nativePlugin = alpha.nativePlugin,
            dataFolder = alpha.dataFolder,
            jarFile = alpha.jarFile,
            pluginClassLoader = alpha.classLoader
        )
        val sessionB = BukkitRuntime.createSession(
            nativePlugin = beta.nativePlugin,
            dataFolder = beta.dataFolder,
            jarFile = beta.jarFile,
            pluginClassLoader = beta.classLoader
        )
        val events = CopyOnWriteArrayList<String>()
        try {
            // Bukkit 先依次加载全部插件，再按各自 load 阶段启用：A 先加载，但 B（如 load: STARTUP）先启用
            sessionA.lifeCycle(LifeCycle.CONST)
            sessionB.lifeCycle(LifeCycle.CONST)
            KernelHooks.registerKernelHandler(object : KernelHostHandler {
                override fun id(): String = "test.kernel.enabled-host"
                override fun onKernelStart(hostContext: PluginContext) {
                    events += "start:${hostContext.pluginId}"
                }
                override fun onHostHandoff(oldHost: PluginContext, newHost: PluginContext) {
                    events += "handoff:${oldHost.pluginId}->${newHost.pluginId}"
                }
                override fun onKernelStop(lastHost: PluginContext) {
                    events += "stop:${lastHost.pluginId}"
                }
            })
            assertNull(KernelHooks.getCurrentHost(), "尚无已启用插件时不得选出宿主（未启用的插件无法承载 MeteorInjector 等全服资源）")
            assertEquals(emptyList<String>(), events.toList())

            sessionB.lifeCycle(LifeCycle.ENABLE)
            assertSame(sessionB.context, KernelHooks.getCurrentHost(), "最先启用的插件成为宿主")
            sessionA.lifeCycle(LifeCycle.ENABLE)

            sessionB.close()
            sessionA.close()
            assertEquals(
                listOf("start:KernelBeta", "handoff:KernelBeta->KernelAlpha", "stop:KernelAlpha"),
                events.toList()
            )
        } finally {
            runCatching { sessionB.close() }
            runCatching { sessionA.close() }
            runCatching { beta.classLoader.close() }
            runCatching { alpha.classLoader.close() }
            KernelHooks.resetForTesting()
        }
    }

    @Test
    fun testParallelSystemIsolatesPluginsPropagatesContextAndCleansOnClose() {
        val alpha = createPluginFixture("ParallelAlpha", "1.0.0", "owner: alpha\n", "palpha.Marker")
        val beta = createPluginFixture("ParallelBeta", "1.0.0", "owner: beta\n", "pbeta.Marker")
        val sessionA = BukkitRuntime.createSession(
            nativePlugin = alpha.nativePlugin,
            dataFolder = alpha.dataFolder,
            jarFile = alpha.jarFile,
            pluginClassLoader = alpha.classLoader,
        )
        val sessionB = BukkitRuntime.createSession(
            nativePlugin = beta.nativePlugin,
            dataFolder = beta.dataFolder,
            jarFile = beta.jarFile,
            pluginClassLoader = beta.classLoader,
        )
        try {
            val alphaRuns = AtomicInteger(0)
            val betaRuns = AtomicInteger(0)
            val executionOrder = CopyOnWriteArrayList<String>()
            val capturedOwners = java.util.concurrent.ConcurrentHashMap<String, String>()

            val futureA = taboolib.platform.bukkit.ParallelSystem.registerTask(
                id = "alpha_init",
                dependOn = emptyList(),
                lifeCycle = LifeCycle.ENABLE,
                block = {
                    alphaRuns.incrementAndGet()
                    capturedOwners["alpha"] = TabooLib.activeContext().pluginId
                    Thread.sleep(30)
                    executionOrder += "alpha"
                },
                ctx = sessionA.context,
            )
            val futureB = taboolib.platform.bukkit.ParallelSystem.registerTask(
                id = "beta_init",
                dependOn = listOf("alpha_init"),
                lifeCycle = LifeCycle.ENABLE,
                block = {
                    betaRuns.incrementAndGet()
                    capturedOwners["beta"] = TabooLib.activeContext().pluginId
                    executionOrder += "beta"
                },
                ctx = sessionB.context,
            )

            taboolib.platform.bukkit.ParallelSystem.runTask(LifeCycle.ENABLE, sessionA.context)
            taboolib.platform.bukkit.ParallelSystem.runTask(LifeCycle.ENABLE, sessionB.context)

            futureA.get(5, TimeUnit.SECONDS)
            futureB.get(5, TimeUnit.SECONDS)

            assertEquals(1, alphaRuns.get(), "插件 B 触发 runTask 不得重复执行插件 A 的并行任务")
            assertEquals(1, betaRuns.get())
            assertEquals(listOf("alpha", "beta"), executionOrder.toList(), "跨插件依赖必须按拓扑顺序执行")
            assertEquals("ParallelAlpha", capturedOwners["alpha"], "并行线程必须传播插件 A 的 ScopedContext")
            assertEquals("ParallelBeta", capturedOwners["beta"], "并行线程必须传播插件 B 的 ScopedContext")

            // 关闭插件 A 后应清理其任务 ID（支持热重载重注册），且不影响插件 B
            sessionA.close()
            assertFalse(taboolib.platform.bukkit.ParallelSystem.globalTaskMap.containsKey("alpha_init"))
            assertTrue(taboolib.platform.bukkit.ParallelSystem.globalTaskMap.containsKey("beta_init"))

            val reloaded = createPluginFixture("ParallelAlpha", "1.0.1", "owner: alpha2\n", "palpha.Marker2")
            val sessionA2 = BukkitRuntime.createSession(
                nativePlugin = reloaded.nativePlugin,
                dataFolder = reloaded.dataFolder,
                jarFile = reloaded.jarFile,
                pluginClassLoader = reloaded.classLoader,
            )
            try {
                val f2 = taboolib.platform.bukkit.ParallelSystem.registerTask(
                    id = "alpha_init",
                    dependOn = emptyList(),
                    lifeCycle = LifeCycle.ENABLE,
                    block = {},
                    ctx = sessionA2.context,
                )
                taboolib.platform.bukkit.ParallelSystem.runTask(LifeCycle.ENABLE, sessionA2.context)
                f2.get(5, TimeUnit.SECONDS)
            } finally {
                runCatching { sessionA2.close() }
                runCatching { reloaded.classLoader.close() }
            }
        } finally {
            runCatching { sessionB.close() }
            runCatching { sessionA.close() }
            runCatching { beta.classLoader.close() }
            runCatching { alpha.classLoader.close() }
        }
    }

    @Test
    fun testKernelScopedListenersMountOnceAndHandOffToNextHost() {
        KernelHooks.resetForTesting()
        taboolib.common.platform.KernelBindings.resetForTesting()
        registeredPlugins.clear()
        val alpha = createPluginFixture("LifecycleAlpha", "1.0.0", "owner: alpha\n", "lalpha.Marker")
        val beta = createPluginFixture("LifecycleBeta", "1.0.0", "owner: beta\n", "lbeta.Marker")
        registeredPlugins.add(alpha.nativePlugin)
        registeredPlugins.add(beta.nativePlugin)
        val sessionA = BukkitRuntime.createSession(
            nativePlugin = alpha.nativePlugin,
            dataFolder = alpha.dataFolder,
            jarFile = alpha.jarFile,
            pluginClassLoader = alpha.classLoader,
        )
        val sessionB = BukkitRuntime.createSession(
            nativePlugin = beta.nativePlugin,
            dataFolder = beta.dataFolder,
            jarFile = beta.jarFile,
            pluginClassLoader = beta.classLoader,
        )
        val quitBaseline = PlayerQuitEvent.getHandlerList().registeredListeners.size
        val preLoginBaseline = AsyncPlayerPreLoginEvent.getHandlerList().registeredListeners.size
        val releaseParallel = CountDownLatch(1)
        try {
            sessionA.lifeCycle(LifeCycle.CONST)
            sessionB.lifeCycle(LifeCycle.CONST)
            sessionA.lifeCycle(LifeCycle.ENABLE)
            sessionB.lifeCycle(LifeCycle.ENABLE)

            // 两个插件启用后，@KernelScoped 全服监听各自只挂载 1 份在首个宿主（alpha）上：
            // PlayerQuitEvent = BukkitResources.onQuit + BukkitPlayer.onQuit（2 份，绝不随插件数翻倍成 4 份）
            // AsyncPlayerPreLoginEvent = ParallelSystem.handlePreLogin（1 份）
            val quitListenersAfterBoth = PlayerQuitEvent.getHandlerList().registeredListeners
            val preLoginListenersAfterBoth = AsyncPlayerPreLoginEvent.getHandlerList().registeredListeners
            assertEquals(quitBaseline + 2, quitListenersAfterBoth.size, "N 个插件只能注册 1 份 BukkitResources + 1 份 BukkitPlayer 的 PlayerQuitEvent 监听")
            assertEquals(preLoginBaseline + 1, preLoginListenersAfterBoth.size, "N 个插件只能注册 1 份 ParallelSystem 的 AsyncPlayerPreLoginEvent 监听")
            val addedQuitAfterBoth = quitListenersAfterBoth.drop(quitBaseline)
            assertTrue(addedQuitAfterBoth.all { it.plugin === alpha.nativePlugin })
            assertSame(alpha.nativePlugin, preLoginListenersAfterBoth.last().plugin)

            // 在插件 B 中注册玩家退出回调与并行任务（通过轻量 ASM StubPlayer 规避 Spigot 1.21 Player 接口上缺失的 bungee Dialog 类）
            val playerUuid = java.util.UUID.randomUUID()
            val mockPlayer = createStubPlayer(playerUuid, "HandoffTester")
            val quitContextCaptured = AtomicReference<String?>(null)
            val quitInvokeCount = AtomicInteger(0)
            ScopedContext.runWith(sessionB.context) {
                adaptPlayer(mockPlayer).onQuit(Runnable {
                    quitInvokeCount.incrementAndGet()
                    quitContextCaptured.set(TabooLib.activeContext().pluginId)
                })
            }
            val pendingTask = taboolib.platform.bukkit.ParallelSystem.registerTask(
                id = "handoff_pending",
                dependOn = emptyList(),
                lifeCycle = LifeCycle.ENABLE,
                block = { releaseParallel.await(5, TimeUnit.SECONDS) },
                ctx = sessionB.context,
            )
            taboolib.platform.bukkit.ParallelSystem.runTask(LifeCycle.ENABLE, sessionB.context)

            // 卸载原宿主 alpha -> 自动无缝交接至 beta（仍保持各自 1 份监听）
            sessionA.close()
            val quitAfterHandoff = PlayerQuitEvent.getHandlerList().registeredListeners
            val preLoginAfterHandoff = AsyncPlayerPreLoginEvent.getHandlerList().registeredListeners
            assertEquals(quitBaseline + 2, quitAfterHandoff.size, "宿主交接后全服 PlayerQuitEvent 监听应保持恰好 2 份")
            assertEquals(preLoginBaseline + 1, preLoginAfterHandoff.size, "宿主交接后全服 AsyncPlayerPreLoginEvent 监听应保持恰好 1 份")
            val addedQuitAfterHandoff = quitAfterHandoff.drop(quitBaseline)
            assertTrue(addedQuitAfterHandoff.all { it.plugin === beta.nativePlugin })
            assertSame(beta.nativePlugin, preLoginAfterHandoff.last().plugin)

            // 交接后：PlayerQuitEvent 仍正确触发插件 B 的 onQuit 回调并传播其上下文
            val quitEvent = PlayerQuitEvent(mockPlayer, "left")
            addedQuitAfterHandoff.forEach { it.callEvent(quitEvent) }
            assertEquals(1, quitInvokeCount.get())
            assertEquals("LifecycleBeta", quitContextCaptured.get())

            // 交接后：AsyncPlayerPreLoginEvent 仍正确拦截启动中玩家登录
            val preLoginEvent = AsyncPlayerPreLoginEvent(
                "HandoffTester",
                java.net.InetAddress.getLoopbackAddress(),
                playerUuid,
            )
            preLoginAfterHandoff.last().callEvent(preLoginEvent)
            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, preLoginEvent.loginResult)

            releaseParallel.countDown()
            pendingTask.get(5, TimeUnit.SECONDS)

            // 最后一个存活插件 beta 卸载后，全服监听完全归零
            sessionB.close()
            assertEquals(quitBaseline, PlayerQuitEvent.getHandlerList().registeredListeners.size)
            assertEquals(preLoginBaseline, AsyncPlayerPreLoginEvent.getHandlerList().registeredListeners.size)
        } finally {
            releaseParallel.countDown()
            runCatching { sessionB.close() }
            runCatching { sessionA.close() }
            runCatching { beta.classLoader.close() }
            runCatching { alpha.classLoader.close() }
            taboolib.common.platform.KernelBindings.resetForTesting()
            KernelHooks.resetForTesting()
        }
    }

    @Test
    fun testFoliaLocationSubmitWithoutSchedulerExecutesImmediatelyOnNonFolia() {
        val alpha = createPluginFixture("FoliaSyncAlpha", "1.0.0", "owner: alpha\n", "fsalpha.Marker")
        val session = BukkitRuntime.createSession(
            nativePlugin = alpha.nativePlugin,
            dataFolder = alpha.dataFolder,
            jarFile = alpha.jarFile,
            pluginClassLoader = alpha.classLoader,
        )
        try {
            val ran = AtomicBoolean(false)
            val capturedPluginId = AtomicReference<String?>(null)
            ScopedContext.runWith(session.context) {
                Location(null, 1.0, 64.0, 2.0).submit(useScheduler = false) {
                    ran.set(true)
                    capturedPluginId.set(TabooLib.activeContext().pluginId)
                }
            }
            assertTrue(ran.get(), "非 Folia 环境下 useScheduler=false 必须立即同步执行，不得静默丢弃任务")
            assertEquals("FoliaSyncAlpha", capturedPluginId.get())
        } finally {
            runCatching { session.close() }
            runCatching { alpha.classLoader.close() }
        }
    }

    private fun createStubPlayer(uuid: java.util.UUID, name: String): Player {
        val internal = "taboolib/platform/TestStubPlayer_${System.nanoTime()}"
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internal, null, "java/lang/Object", arrayOf("org/bukkit/entity/Player"))
        cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "uuid", "Ljava/util/UUID;", null, null).visitEnd()
        cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "name", "Ljava/lang/String;", null, null).visitEnd()

        val ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/util/UUID;Ljava/lang/String;)V", null, null)
        ctor.visitCode()
        ctor.visitVarInsn(Opcodes.ALOAD, 0)
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        ctor.visitVarInsn(Opcodes.ALOAD, 0)
        ctor.visitVarInsn(Opcodes.ALOAD, 1)
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internal, "uuid", "Ljava/util/UUID;")
        ctor.visitVarInsn(Opcodes.ALOAD, 0)
        ctor.visitVarInsn(Opcodes.ALOAD, 2)
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internal, "name", "Ljava/lang/String;")
        ctor.visitInsn(Opcodes.RETURN)
        ctor.visitMaxs(2, 3)
        ctor.visitEnd()

        val getUuid = cw.visitMethod(Opcodes.ACC_PUBLIC, "getUniqueId", "()Ljava/util/UUID;", null, null)
        getUuid.visitCode()
        getUuid.visitVarInsn(Opcodes.ALOAD, 0)
        getUuid.visitFieldInsn(Opcodes.GETFIELD, internal, "uuid", "Ljava/util/UUID;")
        getUuid.visitInsn(Opcodes.ARETURN)
        getUuid.visitMaxs(1, 1)
        getUuid.visitEnd()

        val getName = cw.visitMethod(Opcodes.ACC_PUBLIC, "getName", "()Ljava/lang/String;", null, null)
        getName.visitCode()
        getName.visitVarInsn(Opcodes.ALOAD, 0)
        getName.visitFieldInsn(Opcodes.GETFIELD, internal, "name", "Ljava/lang/String;")
        getName.visitInsn(Opcodes.ARETURN)
        getName.visitMaxs(1, 1)
        getName.visitEnd()

        cw.visitEnd()
        val bytes = cw.toByteArray()
        val loader = object : ClassLoader(Player::class.java.classLoader) {
            fun define(): Class<*> = defineClass(internal.replace('/', '.'), bytes, 0, bytes.size)
        }
        return loader.define().getConstructor(java.util.UUID::class.java, String::class.java).newInstance(uuid, name) as Player
    }
}

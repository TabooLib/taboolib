package taboolib.platform

import net.md_5.bungee.api.CommandSender
import net.md_5.bungee.api.ProxyServer
import net.md_5.bungee.api.chat.BaseComponent
import net.md_5.bungee.api.plugin.Command
import net.md_5.bungee.api.plugin.Event
import net.md_5.bungee.api.plugin.Plugin
import net.md_5.bungee.api.plugin.PluginClassloader
import net.md_5.bungee.api.plugin.PluginDescription
import net.md_5.bungee.api.plugin.PluginManager
import net.md_5.bungee.api.scheduler.ScheduledTask
import net.md_5.bungee.api.scheduler.TaskScheduler
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.boot.ClassLoaderRegistry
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
import taboolib.common.runtime.ScopedContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.LifeCycle
import taboolib.common.runtime.PluginContext
import taboolib.platform.dev.BungeePluginHotReloader
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Logger
import javax.tools.ToolProvider

class SharedBungeePlatformTest {

    @TempDir
    lateinit var tempDir: Path

    class DemoBungeeEvent(val value: String) : Event()

    private class FakeTask(
        private val id: Int,
        private val owner: Plugin,
        private val runnable: Runnable,
    ) : ScheduledTask {
        val cancelled = AtomicBoolean(false)
        override fun getId(): Int = id
        override fun getOwner(): Plugin = owner
        override fun getTask(): Runnable = runnable
        override fun cancel() {
            cancelled.set(true)
        }
    }

    private class FakeScheduler : TaskScheduler {
        private val seq = AtomicInteger(0)
        val tasks = CopyOnWriteArrayList<FakeTask>()
        val cancelledOwners = CopyOnWriteArrayList<Plugin>()

        override fun cancel(id: Int) {
            tasks.filter { it.id == id }.forEach { it.cancel() }
        }

        override fun cancel(task: ScheduledTask) {
            task.cancel()
        }

        override fun cancel(plugin: Plugin): Int {
            cancelledOwners += plugin
            var count = 0
            for (t in tasks) {
                if (t.owner === plugin && t.cancelled.compareAndSet(false, true)) count++
            }
            return count
        }

        override fun runAsync(owner: Plugin, task: Runnable): ScheduledTask = add(owner, task)
        override fun schedule(owner: Plugin, task: Runnable, delay: Long, unit: TimeUnit): ScheduledTask = add(owner, task)
        override fun schedule(owner: Plugin, task: Runnable, delay: Long, period: Long, unit: TimeUnit): ScheduledTask = add(owner, task)
        override fun unsafe(): TaskScheduler.Unsafe = throw UnsupportedOperationException()

        private fun add(owner: Plugin, task: Runnable): FakeTask {
            val ft = FakeTask(seq.incrementAndGet(), owner, task)
            tasks += ft
            return ft
        }
    }

    private fun createFakeProxy(pluginsFolder: File): Pair<ProxyServer, FakeScheduler> {
        val scheduler = FakeScheduler()
        val logger = Logger.getLogger("SharedBungeePlatformTest")
        val consoleMessages = CopyOnWriteArrayList<String>()
        val console = createMockSender("CONSOLE", consoleMessages)
        val proxy = object : ProxyServer() {
            private val pm = PluginManager(this)
            override fun getName(): String = "BungeeCord-Test"
            override fun getVersion(): String = "git:BungeeCord-Test:1.21"
            override fun getTranslation(name: String, vararg args: Any?): String = name
            override fun getLogger(): Logger = logger
            override fun getPlayers(): Collection<net.md_5.bungee.api.connection.ProxiedPlayer> = emptyList()
            override fun getPlayer(name: String): net.md_5.bungee.api.connection.ProxiedPlayer? = null
            override fun getPlayer(uuid: java.util.UUID): net.md_5.bungee.api.connection.ProxiedPlayer? = null
            override fun getServers(): Map<String, net.md_5.bungee.api.config.ServerInfo> = emptyMap()
            override fun getServerInfo(name: String): net.md_5.bungee.api.config.ServerInfo? = null
            override fun getPluginManager(): PluginManager = pm
            override fun getConfigurationAdapter(): net.md_5.bungee.api.config.ConfigurationAdapter = throw UnsupportedOperationException()
            override fun setConfigurationAdapter(adapter: net.md_5.bungee.api.config.ConfigurationAdapter) {}
            override fun getReconnectHandler(): net.md_5.bungee.api.ReconnectHandler = throw UnsupportedOperationException()
            override fun setReconnectHandler(handler: net.md_5.bungee.api.ReconnectHandler) {}
            override fun stop() {}
            override fun stop(reason: String) {}
            override fun start() {}
            override fun registerChannel(channel: String) {}
            override fun unregisterChannel(channel: String) {}
            override fun getChannels(): Collection<String> = emptyList()
            override fun getGameVersion(): String = "1.21"
            override fun getProtocolVersion(): Int = 767
            override fun constructServerInfo(name: String, address: java.net.InetSocketAddress, motd: String, restricted: Boolean): net.md_5.bungee.api.config.ServerInfo = throw UnsupportedOperationException()
            override fun getConsole(): CommandSender = console
            override fun getPluginsFolder(): File = pluginsFolder
            override fun getScheduler(): TaskScheduler = scheduler
            override fun getOnlineCount(): Int = 0
            override fun broadcast(message: String) {}
            override fun broadcast(vararg message: BaseComponent) {}
            override fun broadcast(message: BaseComponent) {}
            @Suppress("DEPRECATION")
            private val fakeConfig = Proxy.newProxyInstance(
                net.md_5.bungee.api.ProxyConfig::class.java.classLoader,
                arrayOf(net.md_5.bungee.api.ProxyConfig::class.java)
            ) { _, m, _ ->
                when (m.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            } as net.md_5.bungee.api.ProxyConfig
            override fun getDisabledCommands(): Collection<String> = emptyList()
            @Suppress("DEPRECATION")
            override fun getConfig(): net.md_5.bungee.api.ProxyConfig = fakeConfig
            override fun matchPlayer(match: String): Collection<net.md_5.bungee.api.connection.ProxiedPlayer> = emptyList()
            override fun createTitle(): net.md_5.bungee.api.Title = throw UnsupportedOperationException()
        }
        return proxy to scheduler
    }

    private fun createMockSender(name: String, messages: MutableList<String>): CommandSender {
        return Proxy.newProxyInstance(CommandSender::class.java.classLoader, arrayOf(CommandSender::class.java)) { _, method, args ->
            when (method.name) {
                "getName" -> name
                "hasPermission" -> true
                "sendMessage" -> {
                    val arg = args?.firstOrNull()
                    when (arg) {
                        is String -> messages += arg
                        is BaseComponent -> messages += arg.toPlainText()
                        is Array<*> -> messages += arg.filterIsInstance<BaseComponent>().joinToString("") { it.toPlainText() }
                    }
                    null
                }
                else -> null
            }
        } as CommandSender
    }

    private fun initBungeePlugin(plugin: Plugin, proxy: ProxyServer, name: String, version: String, jarFile: File) {
        val desc = PluginDescription().apply {
            this.name = name
            this.version = version
            this.main = plugin.javaClass.name
            this.file = jarFile
        }
        val init = Plugin::class.java.getDeclaredMethod("init", ProxyServer::class.java, PluginDescription::class.java)
        init.isAccessible = true
        init.invoke(plugin, proxy, desc)
    }

    @Test
    fun testMultiPluginIsolationCleanupAndTabooDevCommand() {
        KernelHooks.resetForTesting()
        val pluginsDir = tempDir.resolve("bc-plugins").toFile().apply { mkdirs() }
        val (proxy, scheduler) = createFakeProxy(pluginsDir)
        val prevProxy = swapProxyInstance(proxy)
        val jarA = writeResourceJar(File(pluginsDir, "Alpha.jar"), "msg.txt", "alpha-data")
        val jarB = writeResourceJar(File(pluginsDir, "Beta.jar"), "msg.txt", "beta-data")

        val clA = URLClassLoader(arrayOf(jarA.toURI().toURL()), javaClass.classLoader)
        val clB = URLClassLoader(arrayOf(jarB.toURI().toURL()), javaClass.classLoader)
        val pluginA = object : Plugin() {}
        val pluginB = object : Plugin() {}
        initBungeePlugin(pluginA, proxy, "Alpha", "1.0.0", jarA)
        initBungeePlugin(pluginB, proxy, "Beta", "2.0.0", jarB)

        val runtime = BungeeRuntime()
        val sessionA = runtime.open(
            PluginContext(pluginA, "Alpha", clA)
                .pluginVersion("1.0.0")
                .dataFolder(File(pluginsDir, "Alpha"))
                .jarFile(jarA)
        )
        val sessionB = runtime.open(
            PluginContext(pluginB, "Beta", clB)
                .pluginVersion("2.0.0")
                .dataFolder(File(pluginsDir, "Beta"))
                .jarFile(jarB)
        )
        try {
            sessionA.lifeCycle(LifeCycle.ENABLE)
            sessionB.lifeCycle(LifeCycle.ENABLE)

            // 1. IO 与资源释放隔离
            val ioA = PlatformFactory.getService<PlatformIO>(sessionA.context)
            val ioB = PlatformFactory.getService<PlatformIO>(sessionB.context)
            assertEquals("Alpha", ioA.pluginId)
            assertEquals("Beta", ioB.pluginId)
            assertEquals("alpha-data", ioA.releaseResourceFile("msg.txt", "out.txt", true).readText())
            assertEquals("beta-data", ioB.releaseResourceFile("msg.txt", "out.txt", true).readText())

            // 2. Listener ScopedContext 传播与隔离
            val received = CopyOnWriteArrayList<String>()
            PlatformFactory.getService<PlatformListener>(sessionA.context).registerListener(DemoBungeeEvent::class.java, 0, false) { ev ->
                received += "A:${TabooLib.activeContext().pluginId}:${ev.value}"
            }
            PlatformFactory.getService<PlatformListener>(sessionB.context).registerListener(DemoBungeeEvent::class.java, 0, false) { ev ->
                received += "B:${TabooLib.activeContext().pluginId}:${ev.value}"
            }
            proxy.pluginManager.callEvent(DemoBungeeEvent("ping1"))
            assertEquals(setOf("A:Alpha:ping1", "B:Beta:ping1"), received.toSet())

            // 3. Command ScopedContext 传播与 /taboo dev list（零插件归属）
            val cmdHits = CopyOnWriteArrayList<String>()
            val structA = CommandStructure("alphaCmd", emptyList(), "", "", "", "", PermissionDefault.TRUE, emptyMap(), false)
            val structB = CommandStructure("betaCmd", emptyList(), "", "", "", "", PermissionDefault.TRUE, emptyMap(), false)
            val emptyCompleter = object : CommandCompleter {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): List<String>? = emptyList()
            }
            getCommandService(sessionA.context).registerCommand(structA, object : CommandExecutor {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): Boolean {
                    cmdHits += "cmdA:${TabooLib.activeContext().pluginId}"
                    return true
                }
            }, emptyCompleter) {}
            getCommandService(sessionB.context).registerCommand(structB, object : CommandExecutor {
                override fun execute(sender: ProxyCommandSender, command: CommandStructure, name: String, args: Array<String>): Boolean {
                    cmdHits += "cmdB:${TabooLib.activeContext().pluginId}"
                    return true
                }
            }, emptyCompleter) {}

            val senderMsgs = CopyOnWriteArrayList<String>()
            val sender = createMockSender("Tester", senderMsgs)
            assertTrue(proxy.pluginManager.dispatchCommand(sender, "alphaCmd"))
            assertTrue(proxy.pluginManager.dispatchCommand(sender, "betaCmd"))
            assertEquals(listOf("cmdA:Alpha", "cmdB:Beta"), cmdHits)

            // /taboo dev list 列出 Alpha [HOST] 和 Beta
            assertTrue(proxy.pluginManager.dispatchCommand(sender, "taboo dev list"))
            assertTrue(senderMsgs.any { it.contains("Alpha") && it.contains("[HOST]") }, "Msgs: $senderMsgs")
            assertTrue(senderMsgs.any { it.contains("Beta") }, "Msgs: $senderMsgs")

            // 4. Executor ScopedContext 传播与卸载取消
            val taskFired = CopyOnWriteArrayList<String>()
            val taskA = getExecutorService(sessionA.context).submit(
                PlatformExecutor.PlatformRunnable(now = false, async = false, delay = 1, period = 1) {
                    taskFired += TabooLib.activeContext().pluginId
                }
            )
            assertNotNull(taskA)
            val fakeTaskA = scheduler.tasks.last()
            fakeTaskA.task.run()
            assertEquals(listOf("Alpha"), taskFired)

            // 5. 卸载 Alpha（当前 HOST）：监听器、命令、调度任务全部清理，Beta 正常，/taboo 依然存活且宿主交接给 Beta
            val metrics = taboolib.common.runtime.RuntimeDiagnostics.of(sessionA.context)
            assertEquals(1, metrics.taskCount)
            assertEquals(1, metrics.listenerCount)
            sessionA.lifeCycle(LifeCycle.DISABLE)
            assertEquals(0, metrics.taskCount)
            assertEquals(0, metrics.listenerCount)
            assertTrue(fakeTaskA.cancelled.get(), "Alpha's scheduled task should be cancelled on disable")

            received.clear()
            proxy.pluginManager.callEvent(DemoBungeeEvent("ping2"))
            assertEquals(listOf("B:Beta:ping2"), received)

            assertFalse(proxy.pluginManager.dispatchCommand(sender, "alphaCmd"))
            assertTrue(proxy.pluginManager.dispatchCommand(sender, "betaCmd"))

            senderMsgs.clear()
            assertTrue(proxy.pluginManager.dispatchCommand(sender, "taboo dev list"))
            assertTrue(senderMsgs.any { it.contains("Beta") && it.contains("[HOST]") }, "Host should hand off to Beta: $senderMsgs")

            // 6. 卸载最后一个插件 Beta：/taboo 自动注销
            sessionB.lifeCycle(LifeCycle.DISABLE)
            assertFalse(proxy.pluginManager.dispatchCommand(sender, "taboo dev list"))
        } finally {
            runCatching { sessionA.close() }
            runCatching { sessionB.close() }
            clA.close()
            clB.close()
            KernelHooks.resetForTesting()
            swapProxyInstance(prevProxy)
        }
    }

    @Test
    fun testBungeePlayerEqualsOnQuitNullLocaleAndResourceCleanup() {
        KernelHooks.resetForTesting()
        val pluginsDir = tempDir.resolve("bc-player").toFile().apply { mkdirs() }
        val (proxy, _) = createFakeProxy(pluginsDir)
        val prevProxy = swapProxyInstance(proxy)
        val jarA = writeResourceJar(File(pluginsDir, "PlayerAlpha.jar"), "k.txt", "a")
        val jarB = writeResourceJar(File(pluginsDir, "PlayerBeta.jar"), "k.txt", "b")
        val clA = URLClassLoader(arrayOf(jarA.toURI().toURL()), javaClass.classLoader)
        val clB = URLClassLoader(arrayOf(jarB.toURI().toURL()), javaClass.classLoader)
        val pluginA = object : Plugin() {}
        val pluginB = object : Plugin() {}
        initBungeePlugin(pluginA, proxy, "PlayerAlpha", "1.0.0", jarA)
        initBungeePlugin(pluginB, proxy, "PlayerBeta", "1.0.0", jarB)

        val runtime = BungeeRuntime()
        val sessionA = runtime.open(PluginContext(pluginA, "PlayerAlpha", clA).dataFolder(File(pluginsDir, "PlayerAlpha")).jarFile(jarA))
        val sessionB = runtime.open(PluginContext(pluginB, "PlayerBeta", clB).dataFolder(File(pluginsDir, "PlayerBeta")).jarFile(jarB))
        try {
            sessionA.lifeCycle(LifeCycle.ENABLE)
            sessionB.lifeCycle(LifeCycle.ENABLE)

            val uid = java.util.UUID.randomUUID()
            val proxiedPlayer = Proxy.newProxyInstance(
                net.md_5.bungee.api.connection.ProxiedPlayer::class.java.classLoader,
                arrayOf(net.md_5.bungee.api.connection.ProxiedPlayer::class.java)
            ) { _, method, _ ->
                when (method.name) {
                    "getUniqueId" -> uid
                    "getName" -> "BungeeBot"
                    "getLocale" -> null // 客户端未发送设置包时 BungeeCord 返回 null
                    "getPing" -> 12
                    "hashCode" -> uid.hashCode()
                    "equals" -> false
                    else -> null
                }
            } as net.md_5.bungee.api.connection.ProxiedPlayer

            val p1 = taboolib.platform.type.BungeePlayer(proxiedPlayer)
            val p2 = taboolib.platform.type.BungeePlayer(proxiedPlayer)
            assertEquals(p1, p2, "BungeePlayer instances for same UUID must be equal")
            assertEquals(p1.hashCode(), p2.hashCode())
            assertTrue(p1.locale.isNotEmpty(), "Null ProxiedPlayer.locale must fall back instead of throwing NPE")

            // 注册 onQuit（A 和 B 各挂一个）与 throttle<ProxyPlayer>
            val fired = CopyOnWriteArrayList<String>()
            val throttleHits = AtomicInteger(0)
            // 确保 BungeeResources 完成全局类型注册
            BungeeResources
            val throttle = ScopedContext.callWith(sessionA.context) {
                p1.onQuit { fired += "A:${TabooLib.activeContext().pluginId}" }
                taboolib.common.function.throttle<taboolib.common.platform.ProxyPlayer>(60_000L) { throttleHits.incrementAndGet() }
            }
            ScopedContext.runWith(sessionB.context) {
                p2.onQuit { fired += "B:${TabooLib.activeContext().pluginId}" }
            }
            throttle(p1)
            throttle(p2) // 同一 UUID 应命中节流
            assertEquals(1, throttleHits.get(), "Throttle must recognize equal BungeePlayer instance")

            // 关闭插件 B：其 onQuit 回调必须被自动摘除，不影响插件 A
            sessionB.lifeCycle(LifeCycle.DISABLE)

            // 触发玩家断连事件（通过 BungeePlayer 伴生对象 + BungeeResources 清理）
            val disconnectEvent = net.md_5.bungee.api.event.PlayerDisconnectEvent(proxiedPlayer)
            taboolib.platform.type.BungeePlayer.onQuit(disconnectEvent)
            ScopedContext.runWith(sessionA.context) {
                BungeeResources.onQuit(disconnectEvent)
            }

            assertEquals(listOf("A:PlayerAlpha"), fired)
            assertFalse(throttle.throttleMap.containsKey(p2), "BungeeResources.onQuit must clear ProxyPlayer throttle entry")
            throttle(p2)
            assertEquals(2, throttleHits.get(), "After disconnect cleanup, throttle should fire again")
        } finally {
            runCatching { sessionA.close() }
            runCatching { sessionB.close() }
            clA.close()
            clB.close()
            KernelHooks.resetForTesting()
            swapProxyInstance(prevProxy)
        }
    }

    private fun swapProxyInstance(proxy: ProxyServer?): ProxyServer? {
        val f = ProxyServer::class.java.getDeclaredField("instance")
        f.isAccessible = true
        val prev = f.get(null) as? ProxyServer
        f.set(null, proxy)
        return prev
    }

    @Test
    fun testBungeeHotReloaderLiveJarOverwriteGuardrailsAndClassLoaderCleanup() {
        val pluginsDir = tempDir.resolve("bc-reload").toFile().apply { mkdirs() }
        val (proxy, scheduler) = createFakeProxy(pluginsDir)
        val pm = proxy.pluginManager

        // 编译两个真实 BungeeCord Plugin JAR（v1 与 v2）
        val leafJar = File(pluginsDir, "ReloadLeaf.jar")
        buildCompiledBungeePluginJar(leafJar, "ReloadLeaf", "1.0.0", "com.test.bungee.LeafPlugin", "V1")

        // 用真实 PluginClassloader 加载 v1
        val clV1 = PluginClassloader(arrayOf(leafJar.toURI().toURL()))
        val pluginV1 = clV1.loadClass("com.test.bungee.LeafPlugin").getDeclaredConstructor().newInstance() as Plugin
        initBungeePlugin(pluginV1, proxy, "ReloadLeaf", "1.0.0", leafJar)
        @Suppress("UNCHECKED_CAST")
        val pluginsMap = PluginManager::class.java.getDeclaredField("plugins").apply { isAccessible = true }.get(pm) as MutableMap<String, Plugin>
        pluginsMap["ReloadLeaf"] = pluginV1
        pluginV1.onLoad()
        pluginV1.onEnable()

        // 注册一个硬依赖插件，测试护栏
        val consumerPlugin = object : Plugin() {}
        val consumerDesc = PluginDescription().apply {
            name = "Consumer"
            version = "1.0.0"
            main = consumerPlugin.javaClass.name
            depends = setOf("ReloadLeaf")
            file = File(pluginsDir, "Consumer.jar")
        }
        val initM = Plugin::class.java.getDeclaredMethod("init", ProxyServer::class.java, PluginDescription::class.java).apply { isAccessible = true }
        initM.invoke(consumerPlugin, proxy, consumerDesc)
        pluginsMap["Consumer"] = consumerPlugin

        val depPool = ClassLoaderRegistry.acquire("taboolib:deps", javaClass.classLoader, "ReloadLeaf")
        val corePool = ClassLoaderRegistry.acquire("taboolib:core:6_4", depPool.loader(), "ReloadLeaf")
        try {
            // 1. 硬依赖默认拒绝
            val blocked = BungeePluginHotReloader.reload(proxy, "ReloadLeaf", force = false)
            assertFalse(blocked.success)
            assertTrue(blocked.message.contains("Consumer"), "Got: ${blocked.message}")

            // 2. 覆盖磁盘 JAR 为 v2.0.0 并带 --force 执行热重载
            val weakClV1 = WeakReference(clV1)
            buildCompiledBungeePluginJar(leafJar, "ReloadLeaf", "2.0.0", "com.test.bungee.LeafPlugin", "V2")
            val reloaded = BungeePluginHotReloader.reload(proxy, "ReloadLeaf", force = true)
            assertTrue(reloaded.success, "Expected reload success, got: ${reloaded.message}")
            assertTrue(reloaded.warnings.any { it.contains("Consumer") })

            val current = pm.getPlugin("ReloadLeaf")
            assertNotNull(current)
            assertEquals("2.0.0", current!!.description.version)
            assertEquals("V2", current.javaClass.getMethod("tag").invoke(current))
            assertTrue(scheduler.cancelledOwners.any { it === pluginV1 })

            // 3. 验证旧 PluginClassloader 已从静态 PluginClassloader.allLoaders 中摘除
            @Suppress("UNCHECKED_CAST")
            val allLoaders = PluginClassloader::class.java.getDeclaredField("allLoaders").apply { isAccessible = true }.get(null) as MutableSet<Any?>
            assertFalse(allLoaders.contains(weakClV1.get()), "Old PluginClassloader must be evicted from static allLoaders")

            // 清理新加载器避免影响后续测试
            val newCl = current.javaClass.classLoader
            allLoaders.remove(newCl)
            (newCl as? java.io.Closeable)?.close()
        } finally {
            corePool.close()
            depPool.close()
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

    private fun buildCompiledBungeePluginJar(outJar: File, name: String, version: String, mainClass: String, tag: String) {
        val work = tempDir.resolve("cmp-$name-$tag-${System.nanoTime()}")
        val srcDir = work.resolve("src")
        val clsDir = work.resolve("classes")
        Files.createDirectories(clsDir)
        val pkg = mainClass.substringBeforeLast('.')
        val simple = mainClass.substringAfterLast('.')
        val srcFile = srcDir.resolve(mainClass.replace('.', '/') + ".java")
        Files.createDirectories(srcFile.parent)
        Files.write(srcFile, (
            "package $pkg;\n" +
            "import net.md_5.bungee.api.plugin.Plugin;\n" +
            "public class $simple extends Plugin {\n" +
            "    public String tag() { return \"$tag\"; }\n" +
            "}\n"
        ).toByteArray(StandardCharsets.UTF_8))
        val compiler = ToolProvider.getSystemJavaCompiler()
        assertNotNull(compiler)
        val cp = System.getProperty("java.class.path")
        compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8).use { fm ->
            val ok = compiler.getTask(
                null, fm, null,
                listOf("-cp", cp, "-d", clsDir.toString(), "-source", "8", "-target", "8"),
                null, fm.getJavaFileObjectsFromFiles(listOf(srcFile.toFile()))
            ).call()
            assertTrue(ok)
        }
        JarOutputStream(FileOutputStream(outJar)).use { jos ->
            val relClass = mainClass.replace('.', '/') + ".class"
            jos.putNextEntry(JarEntry(relClass))
            jos.write(Files.readAllBytes(clsDir.resolve(relClass)))
            jos.closeEntry()
            jos.putNextEntry(JarEntry("bungee.yml"))
            jos.write("name: $name\nversion: $version\nmain: $mainClass\n".toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
        }
    }
}

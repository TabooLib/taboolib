package taboolib.platform.dev

import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.command.CommandSender
import org.bukkit.command.SimpleCommandMap
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginBase
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginLoader
import org.bukkit.plugin.PluginManager
import org.bukkit.configuration.file.FileConfiguration
import org.bukkit.generator.ChunkGenerator
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import taboolib.boot.ClassLoaderRegistry
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Logger

class BukkitPluginHotReloaderTest {

    @TempDir
    lateinit var tempDir: Path

    open class StubPlugin(
        private val desc: PluginDescriptionFile,
        private val folder: File,
        private val onLoadCb: () -> Unit,
        private val onDisableCb: () -> Unit,
        private val onEnableCb: () -> Unit,
    ) : PluginBase() {
        private var enabled = true

        override fun getDataFolder(): File = folder
        override fun getDescription(): PluginDescriptionFile = desc
        override fun getConfig(): FileConfiguration = throw UnsupportedOperationException()
        override fun getResource(filename: String): InputStream? = null
        override fun saveConfig() {}
        override fun saveDefaultConfig() {}
        override fun saveResource(resourcePath: String, replace: Boolean) {}
        override fun reloadConfig() {}
        override fun getPluginLoader(): PluginLoader = throw UnsupportedOperationException()
        override fun getServer(): Server = Bukkit.getServer()
        override fun isEnabled(): Boolean = enabled
        override fun onDisable() {
            enabled = false
            onDisableCb()
        }
        override fun onLoad() {
            onLoadCb()
        }
        override fun onEnable() {
            enabled = true
            onEnableCb()
        }
        override fun isNaggable(): Boolean = false
        override fun setNaggable(canNag: Boolean) {}
        override fun getDefaultWorldGenerator(worldName: String, id: String?): ChunkGenerator? = null
        override fun getDefaultBiomeProvider(worldName: String, id: String?): org.bukkit.generator.BiomeProvider? = null
        override fun getLogger(): Logger = Logger.getLogger(desc.name)
        override fun onCommand(
            sender: CommandSender,
            command: org.bukkit.command.Command,
            label: String,
            args: Array<out String>
        ): Boolean = false
        override fun onTabComplete(
            sender: CommandSender,
            command: org.bukkit.command.Command,
            alias: String,
            args: Array<out String>
        ): List<String>? = null
    }

    @Test
    fun testGuardrailsAndReloadLifecycleWithKeepAlivePool() {
        val pluginsDir = tempDir.resolve("plugins").toFile().apply { mkdirs() }
        val remappedDir = File(pluginsDir, ".paper-remapped").apply { mkdirs() }

        val originalLeafJar = writePluginJar(
            File(pluginsDir, "LeafPlugin.jar"),
            "com.example.LeafPluginImpl",
            pluginYml = "name: LeafPlugin\nversion: 1.0.0\nmain: com.example.LeafPluginImpl\n"
        )
        val remappedLeafJar = writePluginJar(
            File(File(remappedDir, "unknown-origin").apply { mkdirs() }, "LeafPlugin-1795953693978.jar"),
            "com.example.LeafPluginImpl",
            pluginYml = "name: LeafPlugin\nversion: 1.0.0\nmain: com.example.LeafPluginImpl\n"
        )
        val paperOnlyJar = writePluginJar(
            File(pluginsDir, "PaperOnly.jar"),
            "com.example.PaperOnlyImpl",
            pluginYml = null,
            paperYml = "name: PaperOnly\nversion: 1.0.0\nmain: com.example.PaperOnlyImpl\n"
        )
        val depJar = writePluginJar(
            File(pluginsDir, "ConsumerPlugin.jar"),
            "com.example.ConsumerImpl",
            pluginYml = "name: ConsumerPlugin\nversion: 1.0.0\nmain: com.example.ConsumerImpl\ndepend: [LeafPlugin]\n"
        )

        val fakePm = FakePluginManager(noopPluginManager())
        val server = createFakeServer(fakePm)
        val prevServer = swapBukkitServer(server)

        // 模拟全服唯一存活的共享层租约
        val depPool = ClassLoaderRegistry.acquire("taboolib:deps", javaClass.classLoader, "LeafPlugin")
        val corePool = ClassLoaderRegistry.acquire("taboolib:core:6_4", depPool.loader(), "LeafPlugin")
        try {
            // 1. 测试 Paper 原生 paper-plugin.yml 护栏
            fakePm.registerMockPlugin("PaperOnly", "1.0.0", paperOnlyJar, "com.example.PaperOnlyImpl", emptyList(), emptyList())
            val paperRes = BukkitPluginHotReloader.reload("PaperOnly")
            assertFalse(paperRes.success)
            assertTrue(paperRes.message.contains("paper-plugin.yml"), "Got: ${paperRes.message}")

            // 2. 测试硬依赖护栏（未传 --force 时拒绝）
            val leafPlugin = fakePm.registerMockPlugin("LeafPlugin", "1.0.0", remappedLeafJar, "com.example.LeafPluginImpl", emptyList(), emptyList()) {
                // 模拟卸载时释放全服最后一个插件的 DepPool/CorePool 租约
                corePool.close()
                depPool.close()
            }
            fakePm.registerMockPlugin("ConsumerPlugin", "1.0.0", depJar, "com.example.ConsumerImpl", listOf("LeafPlugin"), emptyList())

            val blocked = BukkitPluginHotReloader.reload("LeafPlugin", force = false)
            assertFalse(blocked.success)
            assertTrue(blocked.message.contains("ConsumerPlugin"), "Got: ${blocked.message}")
            assertTrue(leafPlugin.isEnabled, "Blocked reload must not disable target plugin")

            // 验证 .paper-remapped 解包指向原始 plugins/LeafPlugin.jar
            assertEquals(originalLeafJar.canonicalFile, BukkitPluginHotReloader.resolveOriginalJar(leafPlugin)?.canonicalFile)

            // 3. 传 --force 时放行重载，且保活租约确保 DepPool/CorePool 在卸载窗口中未被关闭
            val depLoaderBefore = depPool.loader()
            val coreLoaderBefore = corePool.loader()
            lateinit var newContext: PluginContext
            fakePm.onLoadFile = { file ->
                assertEquals(originalLeafJar.canonicalFile, file.canonicalFile, "Should load original unwrapped JAR")
                val reacquiredDeps = ClassLoaderRegistry.acquireExisting("taboolib:deps", "LeafPlugin-v2")
                val reacquiredCore = ClassLoaderRegistry.acquireExisting("taboolib:core:6_4", "LeafPlugin-v2")
                assertNotNull(reacquiredDeps, "DepPool must stay pinned during sole-plugin hot reload")
                assertNotNull(reacquiredCore, "CorePool must stay pinned during sole-plugin hot reload")
                assertSame(depLoaderBefore, reacquiredDeps!!.loader())
                assertSame(coreLoaderBefore, reacquiredCore!!.loader())
                fakePm.registerMockPlugin("LeafPlugin", "2.0.0", file, "com.example.LeafPluginImpl", emptyList(), emptyList()).also { fresh ->
                    newContext = PluginContext("LeafPlugin", "2.0.0", tempDir.toFile(), file, fresh.javaClass.classLoader, fresh)
                    newContext.currentLifeCycle = taboolib.common.LifeCycle.ENABLE
                    newContext.registerLifeCycleTask(taboolib.common.LifeCycle.RELOAD, 0) { fakePm.events += "awake-reload" }
                    taboolib.common.platform.Plugin.setInstance(object : taboolib.common.platform.Plugin() {
                        override fun onReload() { fakePm.events += "main-reload" }
                    }, newContext)
                    KernelHooks.onPluginAttach(newContext)
                }
            }

            val reloaded = BukkitPluginHotReloader.reload("LeafPlugin", force = true)
            assertTrue(reloaded.success, "Expected success, got: ${reloaded.message}")
            assertTrue(reloaded.warnings.any { it.contains("ConsumerPlugin") })
            assertEquals("2.0.0", fakePm.getPlugin("LeafPlugin")?.description?.version)
            assertTrue(fakePm.events.containsAll(listOf("disable:LeafPlugin", "onLoad:LeafPlugin:2.0.0", "enable:LeafPlugin:2.0.0")))

            assertFalse(fakePm.events.contains("main-reload"))
            taboolib.common.platform.BasicPlatformSession(newContext).lifeCycle(taboolib.common.LifeCycle.ACTIVE)
            assertEquals(listOf("awake-reload", "main-reload"), fakePm.events.takeLast(2))
            KernelHooks.onPluginDetach(newContext)
            newContext.close()

            // 4. 验证 DevCommandKernelHook 经 KernelHooks SPI + PlatformCommand 自动注册、响应 /taboo dev list 并在 1->0 时注销
            KernelHooks.resetForTesting()
            val reloadedPlugin = fakePm.getPlugin("LeafPlugin")!!
            val session = taboolib.platform.BukkitRuntime.createSession(
                nativePlugin = reloadedPlugin,
                pluginId = "LeafPlugin",
                pluginVersion = "2.0.0",
                dataFolder = tempDir.toFile(),
                jarFile = originalLeafJar,
                pluginClassLoader = javaClass.classLoader,
            )
            session.lifeCycle(taboolib.common.LifeCycle.ENABLE)
            val tabooCmd = fakePm.commandMap.getCommand("taboo")
            assertNotNull(tabooCmd, "/taboo command should be registered on KernelHooks start")
            val messages = CopyOnWriteArrayList<String>()
            val opSender = createMockSender(isOp = true, messages = messages)
            tabooCmd!!.execute(opSender, "taboo", arrayOf("dev", "list"))
            assertTrue(messages.any { it.contains("LeafPlugin") && it.contains("HOST") }, "Messages: $messages")

            session.lifeCycle(taboolib.common.LifeCycle.DISABLE)
            assertNull(fakePm.commandMap.getCommand("taboo"), "/taboo command should be unregistered when last plugin detaches")
        } finally {
            KernelHooks.resetForTesting()
            ClassLoaderRegistry.forceCloseAll("taboolib:")
            fakePm.closeLoaders()
            swapBukkitServer(prevServer)
        }
    }

    private fun writePluginJar(out: File, mainClassName: String, pluginYml: String?, paperYml: String? = null): File {
        val internalName = mainClassName.replace('.', '/')
        val superName = StubPlugin::class.java.name.replace('.', '/')
        val ctorDesc = "(Lorg/bukkit/plugin/PluginDescriptionFile;Ljava/io/File;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;)V"
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, superName, null)
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", ctorDesc, null, null)
        mv.visitCode()
        for (i in 0..5) {
            mv.visitVarInsn(Opcodes.ALOAD, i)
        }
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", ctorDesc, false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(6, 6)
        mv.visitEnd()
        cw.visitEnd()

        JarOutputStream(FileOutputStream(out)).use { jos ->
            jos.putNextEntry(JarEntry("$internalName.class"))
            jos.write(cw.toByteArray())
            jos.closeEntry()
            if (pluginYml != null) {
                jos.putNextEntry(JarEntry("plugin.yml"))
                jos.write(pluginYml.toByteArray(StandardCharsets.UTF_8))
                jos.closeEntry()
            }
            if (paperYml != null) {
                jos.putNextEntry(JarEntry("paper-plugin.yml"))
                jos.write(paperYml.toByteArray(StandardCharsets.UTF_8))
                jos.closeEntry()
            }
        }
        return out
    }

    private fun swapBukkitServer(server: Server?): Server? {
        val f = Bukkit::class.java.getDeclaredField("server")
        f.isAccessible = true
        val prev = f.get(null) as? Server
        f.set(null, server)
        return prev
    }

    private fun createFakeServer(pm: FakePluginManager): Server {
        val logger = Logger.getLogger("BukkitPluginHotReloaderTest")
        lateinit var proxy: Server
        proxy = Proxy.newProxyInstance(Server::class.java.classLoader, arrayOf(Server::class.java)) { _, method, _ ->
            when (method.name) {
                "getPluginManager" -> pm
                "isPrimaryThread" -> true
                "getLogger" -> logger
                "getOnlinePlayers" -> emptyList<Any>()
                "getName" -> "FakeServer"
                "getVersion" -> "1.21.1"
                "getBukkitVersion" -> "1.21.1-R0.1-SNAPSHOT"
                else -> null
            }
        } as Server
        pm.attachCommandMap(object : SimpleCommandMap(proxy) {})
        return proxy
    }

    private fun createMockSender(isOp: Boolean, messages: MutableList<String>): CommandSender {
        return Proxy.newProxyInstance(CommandSender::class.java.classLoader, arrayOf(CommandSender::class.java)) { _, method, args ->
            when (method.name) {
                "isOp" -> isOp
                "hasPermission" -> isOp
                "sendMessage" -> {
                    val arg = args?.firstOrNull()
                    if (arg is String) messages += arg
                    else if (arg is Array<*>) arg.filterIsInstance<String>().forEach { messages += it }
                    null
                }
                "getName" -> "CONSOLE"
                else -> null
            }
        } as CommandSender
    }

    private fun noopPluginManager(): PluginManager = Proxy.newProxyInstance(
        PluginManager::class.java.classLoader,
        arrayOf(PluginManager::class.java)
    ) { _, _, _ -> null } as PluginManager

    private class FakePluginManager(delegate: PluginManager) : PluginManager by delegate {

        @JvmField
        val plugins: MutableList<Plugin> = ArrayList()

        @JvmField
        val lookupNames: MutableMap<String, Plugin> = LinkedHashMap()

        lateinit var commandMap: SimpleCommandMap

        val events = ArrayList<String>()
        var onLoadFile: ((File) -> Plugin)? = null
        private val loaders = ArrayList<URLClassLoader>()

        fun attachCommandMap(map: SimpleCommandMap) {
            commandMap = map
        }

        fun closeLoaders() {
            loaders.forEach { runCatching { it.close() } }
            loaders.clear()
        }

        fun registerMockPlugin(
            name: String,
            version: String,
            jarFile: File,
            mainClassName: String,
            depend: List<String>,
            softDepend: List<String>,
            onDisableCallback: (() -> Unit)? = null,
        ): Plugin {
            val yml = buildString {
                appendLine("name: $name")
                appendLine("version: $version")
                appendLine("main: $mainClassName")
                if (depend.isNotEmpty()) appendLine("depend: [${depend.joinToString(", ")}]")
                if (softDepend.isNotEmpty()) appendLine("softdepend: [${softDepend.joinToString(", ")}]")
            }
            val desc = PluginDescriptionFile(ByteArrayInputStream(yml.toByteArray(StandardCharsets.UTF_8)))
            val cl = URLClassLoader(arrayOf(jarFile.toURI().toURL()), javaClass.classLoader)
            loaders += cl
            val cls = cl.loadClass(mainClassName)
            val ctor = cls.getConstructor(
                PluginDescriptionFile::class.java,
                File::class.java,
                Function0::class.java,
                Function0::class.java,
                Function0::class.java
            )
            val instance = ctor.newInstance(
                desc,
                jarFile.parentFile,
                { events += "onLoad:$name:$version" },
                { onDisableCallback?.invoke() },
                {}
            ) as Plugin
            plugins.add(instance)
            lookupNames[name.lowercase()] = instance
            return instance
        }

        override fun getPlugin(name: String): Plugin? = lookupNames[name.lowercase()]
        override fun getPlugins(): Array<Plugin> = plugins.toTypedArray()
        override fun isPluginEnabled(plugin: Plugin?): Boolean = plugin?.isEnabled == true
        override fun isPluginEnabled(name: String): Boolean = getPlugin(name)?.isEnabled == true

        override fun disablePlugin(plugin: Plugin) {
            events += "disable:${plugin.name}"
            plugin.onDisable()
        }

        override fun loadPlugin(file: File): Plugin? {
            return onLoadFile?.invoke(file)
        }

        override fun enablePlugin(plugin: Plugin) {
            plugin.onEnable()
            events += "enable:${plugin.name}:${plugin.description.version}"
        }
    }
}

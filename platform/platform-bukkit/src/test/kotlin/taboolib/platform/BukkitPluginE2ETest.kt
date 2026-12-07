package taboolib.platform

import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.plugin.java.JavaPluginLoader
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import taboolib.common.BinaryCache
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.io.digest
import taboolib.common.io.getRunningClassMap
import taboolib.loader.relocate.JarRelocator
import taboolib.common.runtime.PluginContext
import taboolib.loader.ModuleLoader
import taboolib.boot.PluginManifest
import taboolib.loader.RuntimeLoader
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import taboolib.boot.MavenRepository.Artifact
import javax.tools.ToolProvider
import java.nio.file.Files
import java.util.Collections
import java.util.Enumeration
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.net.URL
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Logger

/**
 * 验证零共享核符号引导壳 {@link BukkitPlugin} 与 {@link BukkitRuntime}：
 * 1. ASM 字节码门禁：断言 BukkitPlugin.class 中严禁引用任何共享核符号；
 * 2. 真实端到端引导：双插件（独立 child-first PluginClassLoader + libraryLoader 字段）通过
 *    BukkitPlugin + Launcher + RuntimeLoader 挂载共享 CorePool BukkitRuntime，按 PluginClassLoader 注册 PluginContext、
 *    完整驱动 onConst/onInit/onLoad/onEnable/onDisable，卸载 A 后自动解绑上下文、refCount 递减且
 *    A 的 PluginClassLoader 被 GC 回收，而 B 保持正常运行。
 */
class BukkitPluginE2ETest {

    private fun invokeReflectedLifeCycle(session: Any, stageName: String) {
        val lcCls = session.javaClass.classLoader.loadClass("taboolib.common.LifeCycle")
        val stage = lcCls.getMethod("valueOf", String::class.java).invoke(null, stageName)
        session.javaClass.getMethod("lifeCycle", lcCls).invoke(session, stage)
    }

    @AfterEach
    fun tearDown() {
        RuntimeLoader.resetForTesting()
    }

    @Test
    fun testTabooBukkitPluginBytecodeContainsZeroL2Symbols() {
        val resource = BukkitPlugin::class.java.name.replace('.', '/') + ".class"
        val bytes = BukkitPlugin::class.java.classLoader.getResourceAsStream(resource)?.use { it.readBytes() }
        assertNotNull(bytes, "Compiled BukkitPlugin.class must be readable")

        val forbiddenRefs = mutableListOf<String>()
        val allowedTabooPrefixes = listOf(
            "taboolib/boot/",
            "taboolib/platform/BukkitPlugin"
        )

        fun inspectType(internalName: String?, location: String) {
            if (internalName == null) return
            val cleaned = if (internalName.startsWith("[")) {
                Type.getType(internalName).elementType.internalName
            } else {
                internalName
            }
            if (cleaned.startsWith("taboolib/") && allowedTabooPrefixes.none { cleaned.startsWith(it) }) {
                forbiddenRefs += "$location -> $cleaned"
            }
        }

        fun inspectDescriptor(desc: String?, location: String) {
            if (desc == null) return
            if (desc.startsWith("(")) {
                val t = Type.getMethodType(desc)
                inspectType(t.returnType.internalName, location)
                t.argumentTypes.forEach { inspectType(it.internalName, location) }
            } else {
                inspectType(Type.getType(desc).internalName, location)
            }
        }

        ClassReader(bytes!!).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visit(version: Int, access: Int, name: String?, signature: String?, superName: String?, interfaces: Array<out String>?) {
                inspectType(superName, "extends")
                interfaces?.forEach { inspectType(it, "implements") }
            }

            override fun visitField(access: Int, name: String?, descriptor: String?, signature: String?, value: Any?) =
                null.also { inspectDescriptor(descriptor, "field:$name") }

            override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                inspectDescriptor(descriptor, "method:$name")
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitTypeInsn(opcode: Int, type: String?) = inspectType(type, "method:$name:type")
                    override fun visitFieldInsn(opcode: Int, owner: String?, fName: String?, fDesc: String?) {
                        inspectType(owner, "method:$name:fieldOwner")
                        inspectDescriptor(fDesc, "method:$name:fieldDesc")
                    }
                    override fun visitMethodInsn(opcode: Int, owner: String?, mName: String?, mDesc: String?, isInterface: Boolean) {
                        inspectType(owner, "method:$name:callOwner")
                        inspectDescriptor(mDesc, "method:$name:callDesc")
                    }
                }
            }
        }, 0)

        assertTrue(
            forbiddenRefs.isEmpty(),
            "TabooBukkitPlugin must NOT contain any direct L2 symbol references, found: $forbiddenRefs"
        )
    }

    /**
     * 模拟 Paper/Spigot 插件类加载器（含 libraryLoader 字段 + child-first 隔离插件自身类）。
     */
    class MockPaperPluginClassLoader(
        urls: Array<URL>,
        parent: ClassLoader,
    ) : URLClassLoader(urls, parent) {

        @JvmField
        var libraryLoader: ClassLoader? = null

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            synchronized(getClassLoadingLock(name)) {
                val loaded = findLoadedClass(name)
                if (loaded != null) return loaded
                if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("sun.") || name.startsWith("jdk.")) {
                    return super.loadClass(name, resolve)
                }
                try {
                    val c = findClass(name)
                    if (resolve) resolveClass(c)
                    return c
                } catch (_: ClassNotFoundException) {
                }
                val lib = libraryLoader
                if (lib != null) {
                    try {
                        val c = lib.loadClass(name)
                        if (resolve) resolveClass(c)
                        return c
                    } catch (_: ClassNotFoundException) {
                    }
                }
                return super.loadClass(name, resolve)
            }
        }

        override fun getResources(name: String): Enumeration<URL> {
            val urls = LinkedHashSet<URL>()
            val local = findResources(name)
            while (local.hasMoreElements()) urls.add(local.nextElement())
            val lib = libraryLoader
            if (lib != null) {
                val fromLib = lib.getResources(name)
                while (fromLib.hasMoreElements()) urls.add(fromLib.nextElement())
            }
            if (!name.startsWith("META-INF/services/taboolib.")) {
                val fromParent = parent?.getResources(name)
                if (fromParent != null) {
                    while (fromParent.hasMoreElements()) urls.add(fromParent.nextElement())
                }
            }
            return Collections.enumeration(urls)
        }
    }

    @Test
    fun testDualTabooBukkitPluginEndToEndLifecycleContextBindingAndUnloadGc(@TempDir tempDir: Path) {
        val repoRoot = findTabooLibRoot()
        val pluginsDir = tempDir.resolve("plugins").toFile().apply { mkdirs() }
        val repoDir = tempDir.resolve("repo").toFile().apply { mkdirs() }
        val cacheDir = tempDir.resolve("cache").toFile().apply { mkdirs() }
        val libDir = tempDir.resolve("libraries").toFile().apply { mkdirs() }

        populateMockMavenRepo(repoRoot, repoDir, tempDir)
        val envProps = buildEnvProperties(repoRoot, repoDir, libDir, cacheDir)

        val alphaJar = buildSharedPluginJar(
            File(pluginsDir, "AlphaShell.jar"),
            pluginId = "AlphaShell",
            pluginPkg = "com.alpha",
            envProps = envProps
        )
        val betaJar = buildSharedPluginJar(
            File(pluginsDir, "BetaShell.jar"),
            pluginId = "BetaShell",
            pluginPkg = "com.beta",
            envProps = envProps
        )

        val serverParent = JavaPlugin::class.java.classLoader
        val pluginClA = MockPaperPluginClassLoader(arrayOf(alphaJar.toURI().toURL()), serverParent)
        val pluginClB = MockPaperPluginClassLoader(arrayOf(betaJar.toURI().toURL()), serverParent)
        try {
            val pluginA = instantiateTestShell(pluginClA, "com.alpha.boot.AlphaTabooPlugin", alphaJar, "AlphaShell", "1.0.0", tempDir.resolve("dataA").toFile())
            val pluginB = instantiateTestShell(pluginClB, "com.beta.boot.BetaTabooPlugin", betaJar, "BetaShell", "2.0.0", tempDir.resolve("dataB").toFile())

            // 4. 验证两个插件共享同一 L2 TabooLib / PluginContext 类，且按 PluginClassLoader 自动注册互不串扰
            val tabooLibA = pluginClA.loadClass("taboolib.common.TabooLib")
            val tabooLibB = pluginClB.loadClass("taboolib.common.TabooLib")
            assertSame(tabooLibA, tabooLibB, "Both plugins must share the exact same L2 TabooLib class")
            val contextOfOrNull = tabooLibA.getMethod("contextOfOrNull", Class::class.java)
            val ctxA = contextOfOrNull.invoke(null, pluginA.javaClass)
            val ctxB = contextOfOrNull.invoke(null, pluginB.javaClass)
            assertNotNull(ctxA)
            assertNotNull(ctxB)
            assertSame(ctxA.javaClass, ctxB.javaClass, "Both contexts must share the exact same L2 PluginContext class")
            assertEquals("AlphaShell", ctxA.javaClass.getMethod("getPluginId").invoke(ctxA))
            assertEquals("BetaShell", ctxB.javaClass.getMethod("getPluginId").invoke(ctxB))

            // 5. 驱动完整生命周期 onLoad -> onEnable -> onDisable，核查 L2 侧事件记录
            val providerCls = ctxA.javaClass.classLoader.loadClass("taboolib.platform.MockBukkitProvider")
            @Suppress("UNCHECKED_CAST")
            val events = providerCls.getField("EVENTS").get(null) as MutableList<String>

            pluginA.onLoad()
            pluginB.onLoad()
            pluginA.onEnable()
            pluginB.onEnable()
            assertTrue(events.containsAll(listOf(
                "const:AlphaShell", "init:AlphaShell", "load:AlphaShell", "enable:AlphaShell",
                "const:BetaShell", "init:BetaShell", "load:BetaShell", "enable:BetaShell"
            )), "Both plugins must complete CONST/INIT/LOAD/ENABLE in shared L2: $events")

            // 6. 仅卸载插件 A：验证 onDisable 执行、Alpha 上下文解绑、libraryLoader 还原，Beta 仍存活
            pluginA.onDisable()

            assertTrue(events.contains("disable:AlphaShell"), "AlphaShell onDisable must be invoked")
            assertNull(contextOfOrNull.invoke(null, pluginA.javaClass), "Alpha context must be unregistered on disable")
            assertNotNull(contextOfOrNull.invoke(null, pluginB.javaClass), "Beta context must remain intact")
            assertNull(pluginClA.libraryLoader, "Alpha libraryLoader field must be restored on detach")
            pluginClA.close()

            // 验证 Beta 继续存活并正常卸载
            pluginB.onDisable()
            assertTrue(events.contains("disable:BetaShell"))
            assertNull(contextOfOrNull.invoke(null, pluginB.javaClass))
            assertNull(pluginClB.libraryLoader)
        } finally {
            runCatching { pluginClA.close() }
            runCatching { pluginClB.close() }
        }
    }

    @Test
    fun testUnloadedTabooBukkitPluginClassLoaderIsGarbageCollected(@TempDir tempDir: Path) {
        val repoRoot = findTabooLibRoot()
        val pluginsDir = tempDir.resolve("plugins").toFile().apply { mkdirs() }
        val repoDir = tempDir.resolve("repo").toFile().apply { mkdirs() }
        val cacheDir = tempDir.resolve("cache").toFile().apply { mkdirs() }
        val libDir = tempDir.resolve("libraries").toFile().apply { mkdirs() }

        populateMockMavenRepo(repoRoot, repoDir, tempDir)
        val envProps = buildEnvProperties(repoRoot, repoDir, libDir, cacheDir)

        val alphaJar = buildSharedPluginJar(
            File(pluginsDir, "AlphaGc.jar"),
            pluginId = "AlphaGc",
            pluginPkg = "com.alphagc",
            envProps = envProps
        )
        val betaJar = buildSharedPluginJar(
            File(pluginsDir, "BetaGc.jar"),
            pluginId = "BetaGc",
            pluginPkg = "com.betagc",
            envProps = envProps
        )
        val serverParent = JavaPlugin::class.java.classLoader

        // 存活中的插件 B 维持 L2 共享核常驻
        val pluginClB = MockPaperPluginClassLoader(arrayOf(betaJar.toURI().toURL()), serverParent)
        try {
            val pluginB = instantiateTestShell(pluginClB, "com.betagc.boot.BetaTabooPlugin", betaJar, "BetaGc", "1.0.0", tempDir.resolve("dataB").toFile())

            // 在独立栈帧中加载、运行并卸载插件 A，返回其 ClassLoader 弱引用
            val weakClA = runAndUnloadShellInIsolatedFrame(
                alphaJar, "com.alphagc.boot.AlphaTabooPlugin", "AlphaGc", tempDir.resolve("dataA").toFile(), serverParent
            )

            for (i in 0 until 25) {
                if (weakClA.get() == null) break
                System.gc()
                Thread.sleep(30)
            }
            assertNull(weakClA.get(), "First-loaded BukkitPlugin PluginClassLoader must be garbage collected after onDisable()")
            val tabooLibB = pluginClB.loadClass("taboolib.common.TabooLib")
            assertNotNull(tabooLibB.getMethod("contextOfOrNull", Class::class.java).invoke(null, pluginB.javaClass))

            pluginB.onDisable()
        } finally {
            runCatching { pluginClB.close() }
        }
    }

    @Test
    fun testRealBukkitRuntimeCreateAndAttachRegistersContextAndUnbindsOnDisable(@TempDir tempDir: Path) {
        val pluginJar = File(tempDir.toFile(), "RealBridgePlugin.jar")

        JarOutputStream(FileOutputStream(pluginJar)).use { jos ->
            val mainCw = ClassWriter(0)
            mainCw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "com/realbridge/Main", null, "java/lang/Object", null)
            mainCw.visitEnd()
            jos.putNextEntry(JarEntry("com/realbridge/Main.class"))
            jos.write(mainCw.toByteArray())
            jos.closeEntry()
        }

        val cl = URLClassLoader(arrayOf(pluginJar.toURI().toURL()), this::class.java.classLoader)
        try {
            val desc = PluginDescriptionFile("RealBridge", "1.2.3", "com.realbridge.Main")
            val dataDir = tempDir.resolve("realbridge-data").toFile()
            val mockPlugin = Proxy.newProxyInstance(
                this::class.java.classLoader,
                arrayOf(Plugin::class.java)
            ) { _, method, _ ->
                when (method.name) {
                    "getName" -> "RealBridge"
                    "getDescription" -> desc
                    "getDataFolder" -> dataDir
                    "getLogger" -> Logger.getLogger("RealBridge")
                    "isEnabled" -> true
                    "toString" -> "MockPlugin(RealBridge)"
                    else -> null
                }
            } as Plugin

            val session = BukkitRuntime.createAndAttach(
                nativePlugin = mockPlugin,
                pluginId = "RealBridge",
                pluginVersion = "1.2.3",
                dataFolder = dataDir,
                jarFile = pluginJar,
                pluginClassLoader = cl,
                pluginPackage = "com.realbridge"
            )

            // 1. 校验 pluginClassLoader 已通过 TabooLib.contextOf 精准绑定至 session.context
            val mainCls = cl.loadClass("com.realbridge.Main")
            assertSame(session.context, TabooLib.contextOf(mainCls), "Plugin class must resolve to session.context")

            // 2. 校验 ProjectScanner.getRunningClassMap(ctx) 精准扫描本插件 JAR
            val classMap = getRunningClassMap(session.context)
            assertTrue(classMap.containsKey("com.realbridge.Main"), "Plugin class must be scanned")

            // 3. 校验 BinaryCache.cacheVersionFor(ctx) 纳入了扫描/MR 格式版本标识
            val ver = BinaryCache.cacheVersionFor(session.context)
            val parts = ver.split(':')
            assertTrue(parts.size == 3 || parts.size == 4, "Cache version must include version/digest/scanRuntimeTag: $ver")
            assertEquals(BinaryCache.scanRuntimeTag(), parts.last(), "Cache version must include shared scanRuntimeTag")

            // 4. 校验 onDisable() 后自动解绑 pluginClassLoader 防止卸载泄漏
            session.lifeCycle(LifeCycle.DISABLE)
            assertNull(TabooLib.contextOfOrNull(mainCls), "Plugin context must be unregistered on session.lifeCycle(LifeCycle.DISABLE)")
        } finally {
            cl.close()
        }
    }

    /**
     * 端到端验证全服共享 CorePool 模块的 `@Inject` 自动发现机制：
     * 1. 在模拟 CorePool 的子优先 URLClassLoader 中挂载带 `META-INF/taboolib/module.properties` 的共享模块 JAR，
     *    内含一个 `@Inject @Awake(ENABLE)` 类和一个未标 `@Inject` 的 `@Awake(ENABLE)` 类；
     * 2. 启动两个独立插件（Alpha / Beta），均驱动 CONST -> INIT -> LOAD -> ENABLE；
     * 3. 断言 `@Inject` 共享模块类按插件上下文精准激活两次（分别收到 `CoreInjectA` / `CoreInjectB`），
     *    未标 `@Inject` 的共享模块类同样按上下文激活；
     * 4. 校验 BinaryCache 版本号包含共享 CorePool 摘要，避免模块集合变更后误命中旧缓存。
     */
    @Test
    fun testSharedCoreHooksActivatePerPluginWithOrWithoutInject(@TempDir tempDir: Path) {
        val repoRoot = findTabooLibRoot()
        val coreModuleJar = tempDir.resolve("shared-demo-module.jar").toFile()

        // 构造共享模块 JAR：包含 META-INF/taboolib/module.properties + @Inject @Awake(ENABLE) 与非 @Inject @Awake(ENABLE)
        val injectedInternal = "taboolib/module/sharedprobe/InjectedSharedHook"
        val nonInjectedInternal = "taboolib/module/sharedprobe/PlainSharedClass"

        fun makeHookClass(internalName: String, withInject: Boolean): ByteArray {
            val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
            cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
            if (withInject) {
                cw.visitAnnotation("Ltaboolib/common/Inject;", true).visitEnd()
            }
            cw.visitField(
                Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
                "ACTIVATED",
                "Ljava/util/List;",
                null,
                null
            ).visitEnd()
            cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
                visitCode()
                visitTypeInsn(Opcodes.NEW, "java/util/concurrent/CopyOnWriteArrayList")
                visitInsn(Opcodes.DUP)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/concurrent/CopyOnWriteArrayList", "<init>", "()V", false)
                visitFieldInsn(Opcodes.PUTSTATIC, internalName, "ACTIVATED", "Ljava/util/List;")
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "onEnable", "()V", null, null).apply {
                visitAnnotation("Ltaboolib/common/platform/Awake;", true).apply {
                    visitEnum("value", "Ltaboolib/common/LifeCycle;", "ENABLE")
                    visitEnd()
                }
                visitCode()
                visitFieldInsn(Opcodes.GETSTATIC, internalName, "ACTIVATED", "Ljava/util/List;")
                visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/TabooLib", "activeContext", "()Ltaboolib/common/runtime/PluginContext;", false)
                visitMethodInsn(Opcodes.INVOKEVIRTUAL, "taboolib/common/runtime/PluginContext", "getPluginId", "()Ljava/lang/String;", false)
                visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z", true)
                visitInsn(Opcodes.POP)
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            cw.visitEnd()
            return cw.toByteArray()
        }

        JarOutputStream(FileOutputStream(coreModuleJar)).use { jos ->
            jos.putNextEntry(JarEntry("$injectedInternal.class"))
            jos.write(makeHookClass(injectedInternal, withInject = true))
            jos.closeEntry()
            jos.putNextEntry(JarEntry("$nonInjectedInternal.class"))
            jos.write(makeHookClass(nonInjectedInternal, withInject = false))
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(
            coreModuleJar,
            "META-INF/taboolib/index",
            { e -> e.hasMetadata() && !e.className.startsWith("taboolib.boot.") }
        )

        val coreBundleJar = jarDirs(
            listOf(
                File(repoRoot, "common/boot/build/classes/java/main"),
                File(repoRoot, "common/common-core/build/classes/java/main"),
                File(repoRoot, "common/common-core/build/resources/main"),
                File(repoRoot, "common/common-util/build/classes/kotlin/main"),
                File(repoRoot, "common/common-util/build/classes/java/main"),
                File(repoRoot, "common/common-platform-api/build/classes/kotlin/main"),
                File(repoRoot, "common/common-platform-api/build/classes/java/main"),
                File(repoRoot, "common/common-light-plugin/build/classes/kotlin/main"),
                File(repoRoot, "common/common-dev/build/classes/kotlin/main"),
                File(repoRoot, "platform/platform-bukkit/build/classes/kotlin/main"),
                File(repoRoot, "platform/platform-bukkit/build/classes/java/main"),
            ),
            tempDir.resolve("mock-core-pool.jar").toFile()
        )
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(
            coreBundleJar,
            "META-INF/taboolib/index",
            { e -> e.hasMetadata() && !e.className.startsWith("taboolib.boot.") }
        )

        val corePoolCl = object : URLClassLoader(
            arrayOf(coreBundleJar.toURI().toURL(), coreModuleJar.toURI().toURL()),
            this::class.java.classLoader
        ) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name.startsWith("taboolib.")) {
                    synchronized(getClassLoadingLock(name)) {
                        val c = findLoadedClass(name) ?: findClass(name)
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                return super.loadClass(name, resolve)
            }
        }

        fun makePluginJar(file: File, mainInternal: String): File {
            JarOutputStream(FileOutputStream(file)).use { jos ->
                val cw = ClassWriter(0)
                cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, mainInternal, null, "java/lang/Object", null)
                cw.visitEnd()
                jos.putNextEntry(JarEntry("$mainInternal.class"))
                jos.write(cw.toByteArray())
                jos.closeEntry()
            }
            org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(file, "META-INF/taboolib/index")
            return file
        }

        val jarA = makePluginJar(tempDir.resolve("CoreInjectA.jar").toFile(), "com/coreinject/a/MainA")
        val jarB = makePluginJar(tempDir.resolve("CoreInjectB.jar").toFile(), "com/coreinject/b/MainB")

        corePoolCl.use { kCl ->
            val clA = URLClassLoader(arrayOf(jarA.toURI().toURL()), kCl)
            val clB = URLClassLoader(arrayOf(jarB.toURI().toURL()), kCl)
            try {
                fun mockPlugin(cl: ClassLoader, name: String, main: String, dataDir: File): Plugin {
                    val desc = PluginDescriptionFile(name, "1.0.0", main)
                    return Proxy.newProxyInstance(cl, arrayOf(Plugin::class.java)) { _, m, _ ->
                        when (m.name) {
                            "getName" -> name
                            "getDescription" -> desc
                            "getDataFolder" -> dataDir
                            "getLogger" -> Logger.getLogger(name)
                            "isEnabled" -> true
                            else -> null
                        }
                    } as Plugin
                }

                val bootCls = kCl.loadClass("taboolib.platform.BukkitRuntime")
                val createM = bootCls.getMethod(
                    "createAndAttach",
                    Plugin::class.java, String::class.java, String::class.java,
                    File::class.java, File::class.java, ClassLoader::class.java, String::class.java
                )
                val dataA = tempDir.resolve("ci-a").toFile()
                val dataB = tempDir.resolve("ci-b").toFile()
                val sessionA = createM.invoke(null, mockPlugin(clA, "CoreInjectA", "com.coreinject.a.MainA", dataA), "CoreInjectA", "1.0.0", dataA, jarA, clA, "com.coreinject.a")
                val sessionB = createM.invoke(null, mockPlugin(clB, "CoreInjectB", "com.coreinject.b.MainB", dataB), "CoreInjectB", "1.0.0", dataB, jarB, clB, "com.coreinject.b")

                fun driveLifecycle(session: Any) {
                    invokeReflectedLifeCycle(session, "CONST")
                    invokeReflectedLifeCycle(session, "INIT")
                    invokeReflectedLifeCycle(session, "LOAD")
                    invokeReflectedLifeCycle(session, "ENABLE")
                }

                driveLifecycle(sessionA)
                driveLifecycle(sessionB)

                val injectedCls = kCl.loadClass(injectedInternal.replace('/', '.'))
                val plainCls = kCl.loadClass(nonInjectedInternal.replace('/', '.'))
                @Suppress("UNCHECKED_CAST")
                val activated = injectedCls.getField("ACTIVATED").get(null) as List<String>
                @Suppress("UNCHECKED_CAST")
                val plainActivated = plainCls.getField("ACTIVATED").get(null) as List<String>

                assertEquals(listOf("CoreInjectA", "CoreInjectB"), activated,
                    "CorePool @Inject @Awake(ENABLE) must execute once per plugin with its own PluginContext")
                assertEquals(activated, plainActivated, "An unmarked shared hook must run for both contexts")

                val binCacheCls = kCl.loadClass("taboolib.common.BinaryCache")
                val binCacheInst = binCacheCls.getField("INSTANCE").get(null)
                val ctxA = sessionA.javaClass.getMethod("getContext").invoke(sessionA)
                val scanner = kCl.loadClass("taboolib.common.io.ProjectScannerKt")
                val candidates = scanner.getMethod("scanClassCandidatesForContext", ctxA.javaClass).invoke(null, ctxA) as Map<*, *>
                assertTrue(plainCls.name in candidates, "Legacy scanner must discover indexed shared classes without @Inject")
                assertTrue(injectedCls.name in candidates, "Old annotated module must remain readable")
                val verA = binCacheCls.getMethod("cacheVersionFor", kCl.loadClass("taboolib.common.runtime.PluginContext"))
                    .invoke(binCacheInst, ctxA) as String
                assertEquals(4, verA.split(':').size, "Cache version under URLClassLoader CorePool must include sharedCoreJarsDigest: $verA")

                invokeReflectedLifeCycle(sessionA, "DISABLE")
                invokeReflectedLifeCycle(sessionB, "DISABLE")
            } finally {
                clA.close()
                clB.close()
            }
        }
    }

    /**
     * 字节码门禁：验证所有核心 Kotlin 上下文敏感 API 已采用 inline + MethodHandles.lookup().lookupClass() -> TabooLib.contextOf(Class) 方案，
     * 且全仓已无残留 @ContextAware 注解。
     */
    @Test
    fun testInlineContextAwareApisEmbedMethodHandlesLookupInRealCompiledBytecode() {
        val repoRoot = findTabooLibRoot()
        val classDirs = listOf(
            File(repoRoot, "common/common-core/build/classes/java/main"),
            File(repoRoot, "common/common-util/build/classes/kotlin/main"),
            File(repoRoot, "common/common-platform-api/build/classes/kotlin/main"),
            File(repoRoot, "platform/platform-bukkit/build/classes/java/main"),
            File(repoRoot, "platform/platform-bukkit/build/classes/kotlin/main"),
            File(repoRoot, "module/bukkit/bukkit-util/build/classes/kotlin/main"),
            File(repoRoot, "module/basic/basic-configuration/build/classes/kotlin/main"),
        )
        classDirs.forEach { dir ->
            assertTrue(dir.isDirectory, "Compiled classes dir must exist: ${dir.absolutePath}")
        }

        val expectedInlineOwners = setOf(
            "taboolib/common/platform/function/IOKt",
            "taboolib/common/platform/function/ExecutorKt",
            "taboolib/common/platform/function/ListenerKt",
            "taboolib/common/platform/function/CommandKt",
            "taboolib/common/platform/function/PluginKt",
            "taboolib/common/platform/function/CommonKt",
            "taboolib/common/platform/PlatformFactory",
            "taboolib/common/io/ProjectScannerKt",
            "taboolib/platform/util/BukkitPluginKt",
            "taboolib/platform/util/MetaKt",
            "taboolib/module/configuration/ConfigLoader\$Companion",
            "taboolib/platform/BukkitCommand\$Companion",
        )
        val ownersWithLookup = mutableSetOf<String>()
        val staleAnnotations = mutableListOf<String>()

        classDirs.forEach { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { clsFile ->
                ClassReader(clsFile.readBytes()).accept(object : ClassVisitor(Opcodes.ASM9) {
                    var owner = ""
                    override fun visit(v: Int, acc: Int, name: String, sig: String?, sup: String?, ifaces: Array<out String>?) {
                        owner = name
                    }

                    override fun visitMethod(acc: Int, name: String, desc: String, sig: String?, exc: Array<out String>?): MethodVisitor {
                        return object : MethodVisitor(Opcodes.ASM9) {
                            var sawLookup = false
                            var sawContextOf = false

                            override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor? {
                                if (descriptor == "Ltaboolib/common/runtime/ContextAware;") {
                                    staleAnnotations += "$owner#$name$desc"
                                }
                                return null
                            }

                            override fun visitMethodInsn(opcode: Int, callOwner: String?, callName: String?, callDesc: String?, itf: Boolean) {
                                if (callOwner == "java/lang/invoke/MethodHandles" && callName == "lookup") {
                                    sawLookup = true
                                }
                                if (callOwner == "taboolib/common/TabooLib" && callName == "contextOf") {
                                    sawContextOf = true
                                }
                            }

                            override fun visitEnd() {
                                if (sawLookup && sawContextOf) {
                                    ownersWithLookup += owner
                                }
                            }
                        }
                    }
                }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            }
        }

        assertTrue(staleAnnotations.isEmpty(), "No @ContextAware annotations should remain: $staleAnnotations")
        val missing = expectedInlineOwners - ownersWithLookup
        assertTrue(missing.isEmpty(), "Expected MethodHandles.lookup() -> TabooLib.contextOf in: $missing")
    }

    /**
     * 回归测试（理事会阻塞项 #2 & #5）：
     * 1. 真实编译产物 platform-bukkit 经 L2 重定位剥离 XItemStack 后，扫描全部 L2 字节码断言 0 处引用
     *    basic-configuration / minecraft-i18n，且 XItemStack 溢出至插件隔离包后正确链接；
     * 2. 共享模式下调用 BukkitIO.info / warning / BukkitExecutor / BukkitListener / BukkitCommand / BukkitAdapter
     *    严禁触发旧 BukkitPlugin.<clinit>（用类加载器陷阱硬拦截验证 0 次加载 BukkitPlugin）。
     */
    @Test
    fun testRealPlatformBukkitImplL2ClosureAndZeroLegacyBukkitPluginClinit(@TempDir tempDir: Path) {
        val repoRoot = findTabooLibRoot()
        val rawBukkitImplJar = jarDirs(
            listOf(
                File(repoRoot, "platform/platform-bukkit/build/classes/kotlin/main"),
                File(repoRoot, "platform/platform-bukkit/build/classes/java/main"),
            ),
            tempDir.resolve("platform-bukkit-6.5.0.jar").toFile()
        )

        // 1. 执行真实共享核重定位，审计全部产物字节码：严禁引用隔离模块（如 minecraft-i18n 的 module/lang/）
        val coreOut = tempDir.resolve("core-platform-bukkit.jar").toFile()
        JarRelocator.relocateCore(rawBukkitImplJar, coreOut)
        val forbiddenCoreRefs = mutableListOf<String>()
        java.util.jar.JarFile(coreOut).use { jf ->
            val entries = jf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (!e.isDirectory && e.name.endsWith(".class")) {
                    val bytes = jf.getInputStream(e).use { it.readBytes() }
                    ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
                        fun checkType(t: String?, where: String) {
                            if (t != null && t.contains("module/lang/")) {
                                forbiddenCoreRefs += "${e.name} ($where) -> $t"
                            }
                        }
                        override fun visitField(acc: Int, n: String?, d: String?, s: String?, v: Any?) =
                            null.also { checkType(d, "field:$n") }
                        override fun visitMethod(acc: Int, n: String?, d: String?, s: String?, ex: Array<out String>?): MethodVisitor {
                            checkType(d, "method:$n")
                            return object : MethodVisitor(Opcodes.ASM9) {
                                override fun visitTypeInsn(op: Int, type: String?) = checkType(type, "type:$n")
                                override fun visitFieldInsn(op: Int, o: String?, fn: String?, fd: String?) {
                                    checkType(o, "fo:$n"); checkType(fd, "fd:$n")
                                }
                                override fun visitMethodInsn(op: Int, o: String?, mn: String?, md: String?, itf: Boolean) {
                                    checkType(o, "mo:$n"); checkType(md, "md:$n")
                                }
                            }
                        }
                    }, 0)
                }
            }
        }
        assertTrue(forbiddenCoreRefs.isEmpty(), "Core platform-bukkit must have ZERO isolated module references, found: $forbiddenCoreRefs")

        // 3. 在隔离加载器中注入带 <clinit> 陷阱的 BukkitPlugin（允许 initialize=false 的反射元数据加载，但一旦执行 <clinit> 立即抛 AssertionError），
        //    实例化真实 BukkitIO / BukkitExecutor / BukkitListener / BukkitCommand / BukkitAdapter 并运行日志，
        //    断言全程 0 次触发旧 BukkitPlugin.<clinit>（彻底杜绝 IsolatedClassLoader.init）。
        val trapBukkitPluginBytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "taboolib/platform/BukkitPlugin", null, "org/bukkit/plugin/java/JavaPlugin", null)
            visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
                visitCode()
                visitTypeInsn(Opcodes.NEW, "java/lang/AssertionError")
                visitInsn(Opcodes.DUP)
                visitLdcInsn("Shared mode platform services must NEVER trigger legacy BukkitPlugin.<clinit>!")
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/AssertionError", "<init>", "(Ljava/lang/Object;)V", false)
                visitInsn(Opcodes.ATHROW)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()

        val urls = listOf(
            File(repoRoot, "common/boot/build/classes/java/main"),
            File(repoRoot, "common/common-core/build/classes/java/main"),
            File(repoRoot, "common/common-util/build/classes/kotlin/main"),
            File(repoRoot, "common/common-util/build/classes/java/main"),
            File(repoRoot, "common/common-platform-api/build/classes/kotlin/main"),
            File(repoRoot, "common/common-platform-api/build/classes/java/main"),
            File(repoRoot, "common/common-light-plugin/build/classes/kotlin/main"),
            File(repoRoot, "common/common-dev/build/classes/kotlin/main"),
            File(repoRoot, "platform/platform-bukkit/build/classes/java/main"),
            File(repoRoot, "platform/platform-bukkit/build/classes/kotlin/main"),
            File(repoRoot, "platform/platform-bukkit/build/classes/java/main"),
        ).map { it.toURI().toURL() }.toTypedArray()

        val trapCl = object : URLClassLoader(urls, this::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name == "taboolib.platform.BukkitPlugin") {
                    synchronized(getClassLoadingLock(name)) {
                        val existing = findLoadedClass(name)
                        if (existing != null) return existing
                        val c = defineClass(name, trapBukkitPluginBytes, 0, trapBukkitPluginBytes.size)
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                if (name.startsWith("taboolib.")) {
                    synchronized(getClassLoadingLock(name)) {
                        val existing = findLoadedClass(name)
                        if (existing != null) return existing
                        val c = findClass(name)
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                return super.loadClass(name, resolve)
            }
        }
        trapCl.use { cl ->
            val bootCls = cl.loadClass("taboolib.platform.BukkitRuntime")
            val desc = PluginDescriptionFile("NoLegacyClinit", "1.0.0", "com.nolegacy.Main")
            val dataDir = tempDir.resolve("nolegacy-data").toFile()
            val pluginJar = jarDirs(emptyList(), tempDir.resolve("nolegacy.jar").toFile())
            val capturedLogs = mutableListOf<String>()
            val logger = Logger.getLogger("NoLegacyClinitTest").apply {
                useParentHandlers = false
                addHandler(object : java.util.logging.Handler() {
                    override fun publish(record: java.util.logging.LogRecord) { capturedLogs += record.message }
                    override fun flush() {}
                    override fun close() {}
                })
            }
            val mockPlugin = Proxy.newProxyInstance(cl, arrayOf(Plugin::class.java)) { _, m, _ ->
                when (m.name) {
                    "getName" -> "NoLegacyClinit"
                    "getDescription" -> desc
                    "getDataFolder" -> dataDir
                    "getLogger" -> logger
                    "isEnabled" -> true
                    else -> null
                }
            } as Plugin

            val createM = bootCls.getMethod(
                "createAndAttach",
                Plugin::class.java, String::class.java, String::class.java,
                File::class.java, File::class.java, ClassLoader::class.java, String::class.java
            )
            val session = createM.invoke(null, mockPlugin, "NoLegacyClinit", "1.0.0", dataDir, pluginJar, cl, "com.nolegacy")
            val io = session.javaClass.getMethod("getIo").invoke(session)
            io.javaClass.getMethod("info", Array<Any>::class.java).invoke(io, arrayOf<Any>("hello-shared-world"))
            io.javaClass.getMethod("warning", Array<Any>::class.java).invoke(io, arrayOf<Any>("warn-shared-world"))
            assertEquals(listOf("hello-shared-world", "warn-shared-world"), capturedLogs)

            // 验证 .plugin 直接返回共享原生 org.bukkit.plugin.Plugin 且全程 0 次触发 BukkitPlugin.<clinit>
            assertSame(mockPlugin, io.javaClass.getMethod("getPlugin").invoke(io))

            invokeReflectedLifeCycle(session, "DISABLE")
        }
    }

    /**
     * 回归测试：
     * 直接加载未经任何 ASM 织入的真实编译产物 bukkit-nms (ProtocolHandler) 与 bukkit-util (MetaKt)，
     * 在开启 BukkitPlugin.<clinit> 陷阱的隔离插件加载器中，于零 ThreadLocal 脱栈线程实际执行：
     * 1. ProtocolHandler.onEnable()（真实 @Awake(ENABLE) 分支 -> injectPacketListener() -> new MeteorInjector(nativePlugin)）；
     * 2. MetaKt.runMeta（内部 inline 展开 MethodHandles.lookup().lookupClass() -> TabooLib.contextOf -> setMeta / removeMeta）；
     * 断言全程零 ASM 织入、0 次触发 BukkitPlugin.<clinit>、且两者均精准获取共享壳原生 org.bukkit.plugin.Plugin！
     */
    @Test
    fun testRealInlineIsolatedProtocolHandlerEnableAndMetaRunWithoutLegacyBukkitPluginClinit(@TempDir tempDir: Path) {
        val repoRoot = findTabooLibRoot()

        // 陷阱 BukkitPlugin：任何 <clinit> 触发立即抛 AssertionError
        val trapBukkitPluginBytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "taboolib/platform/BukkitPlugin", null, "org/bukkit/plugin/java/JavaPlugin", null)
            visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
                visitCode()
                visitTypeInsn(Opcodes.NEW, "java/lang/AssertionError")
                visitInsn(Opcodes.DUP)
                visitLdcInsn("ProtocolHandler ENABLE / MetaKt must NEVER trigger legacy BukkitPlugin.<clinit>!")
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/AssertionError", "<init>", "(Ljava/lang/Object;)V", false)
                visitInsn(Opcodes.ATHROW)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()

        // 记录型 MeteorInjector 桩（与真实 MeteorInjector(Plugin) 签名一致，捕获收到的 Plugin 实例以便验证无需 CraftServer）
        val fakeMeteorBytes = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "taboolib/module/nms/MeteorInjector", null, "java/lang/Object", null)
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "LAST_PLUGIN", "Lorg/bukkit/plugin/Plugin;", null, null).visitEnd()
            visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Lorg/bukkit/plugin/Plugin;)V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitVarInsn(Opcodes.ALOAD, 1)
                visitFieldInsn(Opcodes.PUTSTATIC, "taboolib/module/nms/MeteorInjector", "LAST_PLUGIN", "Lorg/bukkit/plugin/Plugin;")
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitMethod(Opcodes.ACC_PUBLIC, "close", "()V", null, null).apply {
                visitCode(); visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
            }
            visitEnd()
        }.toByteArray()

        val kernelUrls = listOf(
            File(repoRoot, "common/boot/build/classes/java/main"),
            File(repoRoot, "common/common-core/build/classes/java/main"),
            File(repoRoot, "common/common-util/build/classes/kotlin/main"),
            File(repoRoot, "common/common-util/build/classes/java/main"),
            File(repoRoot, "common/common-platform-api/build/classes/kotlin/main"),
            File(repoRoot, "common/common-platform-api/build/classes/java/main"),
            File(repoRoot, "common/common-light-plugin/build/classes/kotlin/main"),
            File(repoRoot, "common/common-dev/build/classes/kotlin/main"),
            File(repoRoot, "platform/platform-bukkit/build/classes/java/main"),
            File(repoRoot, "platform/platform-bukkit/build/classes/kotlin/main"),
            File(repoRoot, "platform/platform-bukkit/build/classes/java/main"),
        ).map { it.toURI().toURL() }.toTypedArray()

        val pluginUrls = listOf(
            File(repoRoot, "module/bukkit-nms/build/classes/kotlin/main"),
            File(repoRoot, "module/bukkit-nms/build/classes/java/main"),
            File(repoRoot, "module/bukkit/bukkit-util/build/classes/kotlin/main"),
        ).map { it.toURI().toURL() }.toTypedArray()

        // 模拟真实分层：kernelCl 托管共享 L2，pluginCl 作为其子加载器托管插件隔离模块（MetaKt / ProtocolHandler）
        val kernelCl = object : URLClassLoader(kernelUrls, this::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name == "taboolib.platform.BukkitPlugin") {
                    synchronized(getClassLoadingLock(name)) {
                        val existing = findLoadedClass(name)
                        if (existing != null) return existing
                        val c = defineClass(name, trapBukkitPluginBytes, 0, trapBukkitPluginBytes.size)
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                if (name.startsWith("taboolib.")) {
                    synchronized(getClassLoadingLock(name)) {
                        val existing = findLoadedClass(name)
                        if (existing != null) return existing
                        val c = findClass(name)
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                return super.loadClass(name, resolve)
            }
        }
        val pluginCl = object : URLClassLoader(pluginUrls, kernelCl) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name == "taboolib.module.nms.MeteorInjector") {
                    synchronized(getClassLoadingLock(name)) {
                        val existing = findLoadedClass(name)
                        if (existing != null) return existing
                        val c = defineClass(name, fakeMeteorBytes, 0, fakeMeteorBytes.size)
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                if (name.startsWith("taboolib.module.nms.") || name.startsWith("taboolib.platform.util.")) {
                    synchronized(getClassLoadingLock(name)) {
                        val existing = findLoadedClass(name)
                        if (existing != null) return existing
                        val c = findClass(name)
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                return super.loadClass(name, resolve)
            }
        }

        kernelCl.use { kCl ->
            pluginCl.use { isolatedCl ->
                // 安装轻量 Mock Bukkit Server
                val servicesManager = org.bukkit.plugin.SimpleServicesManager()
                val pm = Proxy.newProxyInstance(isolatedCl, arrayOf(org.bukkit.plugin.PluginManager::class.java)) { _, m, _ ->
                    if (m.name == "getPlugins") emptyArray<Plugin>() else null
                } as org.bukkit.plugin.PluginManager
                val mockServer = Proxy.newProxyInstance(isolatedCl, arrayOf(org.bukkit.Server::class.java)) { _, m, _ ->
                    when (m.name) {
                        "getPluginManager" -> pm
                        "getServicesManager" -> servicesManager
                        "getLogger" -> Logger.getLogger("SharedNmsServer")
                        "getName" -> "MockPaper"
                        "getVersion" -> "1.21.1-test"
                        "getBukkitVersion" -> "1.21.1-R0.1-SNAPSHOT"
                        else -> null
                    }
                } as org.bukkit.Server
                val serverField = org.bukkit.Bukkit::class.java.getDeclaredField("server").apply { isAccessible = true }
                val prevServer = serverField.get(null)
                serverField.set(null, mockServer)

                try {
                    val bootCls = kCl.loadClass("taboolib.platform.BukkitRuntime")
                    val desc = PluginDescriptionFile("SharedNmsPlugin", "1.0.0", "com.sharednms.Main")
                    val dataDir = tempDir.resolve("sharednms-data").toFile()
                    val pluginJar = jarDirs(emptyList(), tempDir.resolve("sharednms.jar").toFile())
                    val mockPlugin = Proxy.newProxyInstance(isolatedCl, arrayOf(Plugin::class.java)) { _, m, _ ->
                        when (m.name) {
                            "getName" -> "SharedNmsPlugin"
                            "getDescription" -> desc
                            "getDataFolder" -> dataDir
                            "getLogger" -> Logger.getLogger("SharedNmsPlugin")
                            "isEnabled" -> true
                            else -> null
                        }
                    } as Plugin

                    val createM = bootCls.getMethod(
                        "createAndAttach",
                        Plugin::class.java, String::class.java, String::class.java,
                        File::class.java, File::class.java, ClassLoader::class.java, String::class.java
                    )
                    val session = createM.invoke(
                        null, mockPlugin, "SharedNmsPlugin", "1.0.0",
                        dataDir, pluginJar, isolatedCl, "com.sharednms"
                    )

                    // 在脱栈后台线程实际执行真实 ProtocolHandler.onEnable() 与零 ThreadLocal 的 MetaKt.runMeta！
                    val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
                    try {
                        exec.submit {
                            val ctxObj = session.javaClass.getMethod("getContext").invoke(session)
                            val scopedCls = kCl.loadClass("taboolib.common.runtime.ScopedContext")
                            val ctxCls = kCl.loadClass("taboolib.common.runtime.PluginContext")
                            val protoCls = isolatedCl.loadClass("taboolib.module.nms.ProtocolHandler")
                            val protoInst = protoCls.getField("INSTANCE").get(null)
                            val onEnableM = protoCls.getDeclaredMethod("onEnable").apply { isAccessible = true }
                            scopedCls.getMethod("runWith", ctxCls, Runnable::class.java).invoke(null, ctxObj, Runnable {
                                onEnableM.invoke(protoInst)
                            })

                            val meteorCls = isolatedCl.loadClass("taboolib.module.nms.MeteorInjector")
                            assertSame(mockPlugin, meteorCls.getField("LAST_PLUGIN").get(null),
                                "ProtocolHandler.onEnable() must pass shared native Plugin to MeteorInjector without triggering BukkitPlugin.<clinit>")
                            assertEquals("SharedNmsPlugin", protoCls.getMethod("getHostPluginId").invoke(protoInst),
                                "ProtocolHandler.onEnable() must record shared root hostPluginId")

                            // 2. 未织入的真实 MetaKt.runMeta（零 ThreadLocal 脱栈执行，通过 kotlinc 内联的 MethodHandles.lookup().lookupClass() -> ClassValue 精准路由）
                            var capturedMetaVal: org.bukkit.metadata.MetadataValue? = null
                            var removedOwner: Plugin? = null
                            val metadatable = Proxy.newProxyInstance(isolatedCl, arrayOf(org.bukkit.metadata.Metadatable::class.java)) { _, m, args ->
                                when (m.name) {
                                    "setMetadata" -> { capturedMetaVal = args[1] as org.bukkit.metadata.MetadataValue; null }
                                    "removeMetadata" -> { removedOwner = args[1] as Plugin; null }
                                    else -> null
                                }
                            } as org.bukkit.metadata.Metadatable

                            val metaKt = isolatedCl.loadClass("taboolib.platform.util.MetaKt")
                            var ranBody = false
                            metaKt.getMethod("runMeta", org.bukkit.metadata.Metadatable::class.java, String::class.java, Any::class.java, Function0::class.java)
                                .invoke(null, metadatable, "flag", "ok", { ranBody = true })

                            assertTrue(ranBody)
                            assertNotNull(capturedMetaVal)
                            assertSame(mockPlugin, capturedMetaVal!!.owningPlugin, "setMeta must bind shared native Plugin")
                            assertSame(mockPlugin, removedOwner, "removeMeta must pass shared native Plugin")
                        }.get(10, java.util.concurrent.TimeUnit.SECONDS)
                    } finally {
                        exec.shutdownNow()
                    }
                    invokeReflectedLifeCycle(session, "DISABLE")
                } finally {
                    serverField.set(null, prevServer)
                }
            }
        }
    }

    /**
     * 回归测试（第 3 轮理事会阻塞项）：
     * 验证仅含 META-INF/taboolib/nms-proxy/index 与 .bin 代理类（无对应 .class）的共享模式插件在通过
     * BukkitPlatformBootstrap.createSessionFromBootstrap 启动并执行完整 CONST -> INIT -> LOAD -> ENABLE 生命周期时：
     * 1. NMSProxyLoader.initForContext(ctx) 按本插件 JAR 与隔离模块 NMSProxyRuntime 完成 .bin 转译；
     * 2. ProjectScanner 识别 .bin 元数据，ClassVisitorAwake 在 ENABLE 阶段通过本插件 ClassLoader 自动加载并触发 @Awake(ENABLE)（执行转译后字节码）；
     * 3. 业务代码可实际实例化该代理类并调用实例方法；
     * 4. 转译产物仅发布至本插件 ClassLoader，零 L2/父加载器污染。
     */
    @Test
    fun testSharedModeNmsProxyBinTranslationInstantiationAndAwakePerPlugin(@TempDir tempDir: Path) {
        // 1. 生成合法 .class 字节码，封装进 .bin（含 @Awake(LifeCycle.ENABLE) 静态回调 + hello() 实例方法，初始字面量为 16 字节 "RAW_BEFORE_XFORM"）
        val targetInternal = "com/binonly/DemoProxyAwake"
        val rawBinBytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, targetInternal, null, "java/lang/Object", null)
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "AWAKE_RESULT", "Ljava/lang/String;", null, null).visitEnd()
            visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "onEnable", "()V", null, null).apply {
                visitAnnotation("Ltaboolib/common/platform/Awake;", true).apply {
                    visitEnum("value", "Ltaboolib/common/LifeCycle;", "ENABLE")
                    visitEnd()
                }
                visitCode()
                visitLdcInsn("RAW_BEFORE_XFORM")
                visitFieldInsn(Opcodes.PUTSTATIC, targetInternal, "AWAKE_RESULT", "Ljava/lang/String;")
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitMethod(Opcodes.ACC_PUBLIC, "hello", "()Ljava/lang/String;", null, null).apply {
                visitCode()
                visitLdcInsn("RAW_BEFORE_XFORM")
                visitInsn(Opcodes.ARETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()

        // 2. 构造插件隔离模块包下的 com.binonly.taboolib.module.nms.NMSProxyRuntime.transform(String, byte[])：
        // 记录 LAST_NAME，并将等长 16 字节 UTF-8 常量 "RAW_BEFORE_XFORM" 转译为 "TRANSFORMED_OK!!"
        val runtimeInternal = "com/binonly/taboolib/module/nms/NMSProxyRuntime"
        val runtimeBytes = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, runtimeInternal, null, "java/lang/Object", null)
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "LAST_NAME", "Ljava/lang/String;", null, null).visitEnd()
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "transform", "(Ljava/lang/String;[B)[B", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitFieldInsn(Opcodes.PUTSTATIC, runtimeInternal, "LAST_NAME", "Ljava/lang/String;")
                visitTypeInsn(Opcodes.NEW, "java/lang/String")
                visitInsn(Opcodes.DUP)
                visitVarInsn(Opcodes.ALOAD, 1)
                visitFieldInsn(Opcodes.GETSTATIC, "java/nio/charset/StandardCharsets", "ISO_8859_1", "Ljava/nio/charset/Charset;")
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/String", "<init>", "([BLjava/nio/charset/Charset;)V", false)
                visitLdcInsn("RAW_BEFORE_XFORM")
                visitLdcInsn("TRANSFORMED_OK!!")
                visitMethodInsn(
                    Opcodes.INVOKEVIRTUAL,
                    "java/lang/String",
                    "replace",
                    "(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Ljava/lang/String;",
                    false
                )
                visitFieldInsn(Opcodes.GETSTATIC, "java/nio/charset/StandardCharsets", "ISO_8859_1", "Ljava/nio/charset/Charset;")
                visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "getBytes", "(Ljava/nio/charset/Charset;)[B", false)
                visitInsn(Opcodes.ARETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()

        val pluginJar = tempDir.resolve("BinOnlyPlugin.jar").toFile()
        JarOutputStream(FileOutputStream(pluginJar)).use { jos ->
            jos.putNextEntry(JarEntry("META-INF/taboolib/nms-proxy/index"))
            jos.write("com.binonly.DemoProxyAwake\n".toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
            jos.putNextEntry(JarEntry("META-INF/taboolib/nms-proxy/com/binonly/DemoProxyAwake.bin"))
            jos.write(rawBinBytes)
            jos.closeEntry()
            jos.putNextEntry(JarEntry("$runtimeInternal.class"))
            jos.write(runtimeBytes)
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(
            pluginJar,
            "META-INF/taboolib/index",
            customResources = { it.startsWith("META-INF/taboolib/nms-proxy/") && it.endsWith(".bin") }
        )

        val repoRoot = findTabooLibRoot()
        val pluginCl = URLClassLoader(
            arrayOf(
                pluginJar.toURI().toURL(),
                File(repoRoot, "module/bukkit-nms/build/classes/kotlin/main").toURI().toURL(),
                File(repoRoot, "module/bukkit-nms/build/classes/java/main").toURI().toURL(),
                File(repoRoot, "module/bukkit-nms/build/resources/main").toURI().toURL(),
            ),
            this::class.java.classLoader
        )
        try {
            // 前置断言：未启动前 DemoProxyAwake 不可加载（JAR 中没有 .class，仅有 .bin）
            assertThrows(ClassNotFoundException::class.java) {
                Class.forName("com.binonly.DemoProxyAwake", false, pluginCl)
            }
            val desc = PluginDescriptionFile("BinOnlyPlugin", "1.0.0", "com.binonly.boot.Main")
            val dataDir = tempDir.resolve("binonly-data").toFile()
            val mockPlugin = Proxy.newProxyInstance(pluginCl, arrayOf(Plugin::class.java)) { _, m, _ ->
                when (m.name) {
                    "getName" -> "BinOnlyPlugin"
                    "getDescription" -> desc
                    "getDataFolder" -> dataDir
                    "getLogger" -> Logger.getLogger("BinOnlyPlugin")
                    "isEnabled" -> true
                    else -> null
                }
            } as Plugin

            val session = BukkitRuntime.createAndAttach(
                nativePlugin = mockPlugin,
                pluginId = "BinOnlyPlugin",
                pluginVersion = "1.0.0",
                dataFolder = dataDir,
                jarFile = pluginJar,
                pluginClassLoader = pluginCl,
                pluginPackage = "com.binonly"
            )
            // 驱动真实共享生命周期：CONST -> INIT -> LOAD -> ENABLE
            session.lifeCycle(LifeCycle.CONST)
            session.lifeCycle(LifeCycle.INIT)
            session.lifeCycle(LifeCycle.LOAD)
            session.lifeCycle(LifeCycle.ENABLE)

            // 1. 校验隔离模块 NMSProxyRuntime.transform 被精准调用（从显式 pluginPackage=com.binonly 解析，而非错找 com.binonly.boot.taboolib）
            val rtCls = pluginCl.loadClass("com.binonly.taboolib.module.nms.NMSProxyRuntime")
            assertEquals("com.binonly.DemoProxyAwake", rtCls.getField("LAST_NAME").get(null))

            // 2. 校验 @Awake(LifeCycle.ENABLE) 在无 .class 仅 .bin 条件下被自动扫描并执行了转译后的字节码
            val proxyCls = Class.forName("com.binonly.DemoProxyAwake", true, pluginCl)
            assertSame(pluginCl, proxyCls.classLoader, "Translated .bin class must be defined by the plugin's own ClassLoader")
            val translatedJar = File(proxyCls.protectionDomain.codeSource.location.toURI())
            assertEquals(BinaryCache.getCacheFile().resolve("nms-proxy").canonicalFile, translatedJar.canonicalFile.parentFile)
            assertEquals("TRANSFORMED_OK!!", proxyCls.getField("AWAKE_RESULT").get(null),
                "@Awake(ENABLE) on .bin-only class must execute translated bytecode")

            // 3. 校验可正常实例化并调用实例方法
            val instance = proxyCls.getDeclaredConstructor().newInstance()
            assertEquals("TRANSFORMED_OK!!", proxyCls.getMethod("hello").invoke(instance))

            // 4. 校验 L2/父加载器未被污染
            assertThrows(ClassNotFoundException::class.java) {
                Class.forName("com.binonly.DemoProxyAwake", false, this::class.java.classLoader)
            }

            session.lifeCycle(LifeCycle.DISABLE)
            assertNull(TabooLib.contextOfOrNull(proxyCls))
        } finally {
            pluginCl.close()
        }
    }

    /**
     * 回归测试：
     * 当插件的 META-INF/taboolib/nms-proxy/index 指向缺失的 .bin 文件导致 NMSProxyLoader.initForContext 抛错时，
     * BukkitRuntime.createAndAttach 必须在 session 返回前完成确定性异常回滚：
     * 1. 原异常（IllegalStateException: Missing packaged NMSProxy class: ...）完整保留并抛出；
     * 2. 已创建的 PluginContext 被确定性关闭（isClosed == true）并从 TabooLib 上下文表自动解绑；
     * 3. 失败前已转译的半成品类不会被挂载到插件 ClassLoader。
     */
    @Test
    fun testCreateAndAttachRollsBackContextOnBrokenBinIndex(@TempDir tempDir: Path) {
        val firstInternal = "com/brokenbin/FirstOk"
        val firstBytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, firstInternal, null, "java/lang/Object", null)
            visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()

        // 构造隔离模块 NMSProxyRuntime：在转译第一条有效 .bin 时捕获正在初始化的 PluginContext
        val runtimeInternal = "com/brokenbin/taboolib/module/nms/NMSProxyRuntime"
        val ctxDesc = Type.getDescriptor(PluginContext::class.java)
        val runtimeBytes = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, runtimeInternal, null, "java/lang/Object", null)
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "CAPTURED_CTX", ctxDesc, null, null).visitEnd()
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "transform", "(Ljava/lang/String;[B)[B", null, null).apply {
                visitCode()
                visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/TabooLib", "activeContext", "()$ctxDesc", false)
                visitFieldInsn(Opcodes.PUTSTATIC, runtimeInternal, "CAPTURED_CTX", ctxDesc)
                visitVarInsn(Opcodes.ALOAD, 1)
                visitInsn(Opcodes.ARETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()

        val brokenJar = tempDir.resolve("BrokenBinPlugin.jar").toFile()
        JarOutputStream(FileOutputStream(brokenJar)).use { jos ->
            jos.putNextEntry(JarEntry("META-INF/taboolib/nms-proxy/index"))
            jos.write("com.brokenbin.FirstOk\ncom.brokenbin.MissingEntry\n".toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
            jos.putNextEntry(JarEntry("META-INF/taboolib/nms-proxy/com/brokenbin/FirstOk.bin"))
            jos.write(firstBytes)
            jos.closeEntry()
            jos.putNextEntry(JarEntry("$runtimeInternal.class"))
            jos.write(runtimeBytes)
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(
            brokenJar,
            "META-INF/taboolib/index",
            customResources = { it.startsWith("META-INF/taboolib/nms-proxy/") && it.endsWith(".bin") }
        )

        val repoRoot = findTabooLibRoot()
        val brokenCl = URLClassLoader(
            arrayOf(
                brokenJar.toURI().toURL(),
                File(repoRoot, "module/bukkit-nms/build/classes/kotlin/main").toURI().toURL(),
                File(repoRoot, "module/bukkit-nms/build/classes/java/main").toURI().toURL(),
                File(repoRoot, "module/bukkit-nms/build/resources/main").toURI().toURL(),
            ),
            this::class.java.classLoader
        )
        try {
            val desc = PluginDescriptionFile("BrokenBinPlugin", "1.0.0", "com.brokenbin.Main")
            val dataDir = tempDir.resolve("brokenbin-data").toFile()
            val mockPlugin = Proxy.newProxyInstance(brokenCl, arrayOf(Plugin::class.java)) { _, m, _ ->
                when (m.name) {
                    "getName" -> "BrokenBinPlugin"
                    "getDescription" -> desc
                    "getDataFolder" -> dataDir
                    "getLogger" -> Logger.getLogger("BrokenBinPlugin")
                    "isEnabled" -> true
                    else -> null
                }
            } as Plugin

            // 1. 断言原异常完整保留并抛出
            val ex = assertThrows(IllegalStateException::class.java) {
                BukkitRuntime.createAndAttach(
                    nativePlugin = mockPlugin,
                    pluginId = "BrokenBinPlugin",
                    pluginVersion = "1.0.0",
                    dataFolder = dataDir,
                    jarFile = brokenJar,
                    pluginClassLoader = brokenCl,
                    pluginPackage = "com.brokenbin"
                )
            }
            assertTrue(
                ex.message?.contains("Missing packaged NMSProxy class: com.brokenbin.MissingEntry") == true,
                "Original missing .bin exception must be preserved, got: ${ex.message}"
            )

            // 2. 确认捕获到了正在创建的 PluginContext，且失败回滚后已关闭并解绑 ClassLoader
            val rtCls = brokenCl.loadClass("com.brokenbin.taboolib.module.nms.NMSProxyRuntime")
            val capturedCtx = rtCls.getField("CAPTURED_CTX").get(null) as PluginContext?
            assertNotNull(capturedCtx, "ScopedContext should have exposed the creating PluginContext")
            assertTrue(capturedCtx!!.isClosed, "PluginContext must be closed on createAndAttach failure")
            assertNull(TabooLib.contextOfOrNull(rtCls), "PluginClassLoader must be unregistered on createAndAttach failure")

            // 3. 断言失败前转译的半成品 FirstOk 未被挂载至插件 ClassLoader
            assertThrows(ClassNotFoundException::class.java) {
                Class.forName("com.brokenbin.FirstOk", false, brokenCl)
            }
        } finally {
            brokenCl.close()
        }
    }

    /**
     * 回归测试：
     * 无 PaperReflectionHolder、加载器中仅存在 Spigot NMS 类（net.minecraft.server.v1_20_R3.EntityPlayer）、
     * 映射表含 Mojang->Spigot 条目（net.minecraft.server.level.ServerPlayer -> net.minecraft.server.v1_20_R3.EntityPlayer）时：
     * 1. BukkitRuntime.createAndAttach 自动探测并调用 MeteorReflection.initForContext(ctx)，
     *    将 ClassFinder 按插件隔离绑定至 ctx（绝不污染 L2 全局 TabooLib.classFinder）；
     * 2. 在零 ThreadLocal 脱栈后台线程中，未经任何 ASM 织入的真实 RemapHelper.getParameterTypes("(Lnet/minecraft/server/level/ServerPlayer;)V")
     *    经 TabooLib.contextOfOrNull(RemapHelper::class.java)（O(1) ClassValue）精准命中 ctx 的 MeteorReflection ClassFinder
     *    并返回 Spigot 目标类 EntityPlayer；
     * 3. onDisable() 后按上下文隔离的 ClassFinder 随 ctx.close() 释放。
     */
    @Test
    fun testSpigotIsolatedClassHelperResolvesMojangNameToSpigotClassViaPerContextClassFinder(@TempDir tempDir: Path) {
        val repoRoot = findTabooLibRoot()

        val spigotEntityPlayerBytes = ClassWriter(0).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "net/minecraft/server/v1_20_R3/EntityPlayer", null, "java/lang/Object", null)
            visitEnd()
        }.toByteArray()

        val mappingStubBytes = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "taboolib/module/nms/Mapping", null, "java/lang/Object", null)
            visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "classMapMojangToSpigot", "Ljava/util/Map;", null, null).visitEnd()
            visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitVarInsn(Opcodes.ALOAD, 0)
                visitTypeInsn(Opcodes.NEW, "java/util/HashMap")
                visitInsn(Opcodes.DUP)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false)
                visitInsn(Opcodes.DUP)
                visitLdcInsn("net.minecraft.server.level.ServerPlayer")
                visitLdcInsn("net.minecraft.server.v1_20_R3.EntityPlayer")
                visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Map", "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                visitInsn(Opcodes.POP)
                visitFieldInsn(Opcodes.PUTFIELD, "taboolib/module/nms/Mapping", "classMapMojangToSpigot", "Ljava/util/Map;")
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0); visitEnd()
            }
            visitMethod(Opcodes.ACC_PUBLIC, "getClassMapMojangToSpigot", "()Ljava/util/Map;", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitFieldInsn(Opcodes.GETFIELD, "taboolib/module/nms/Mapping", "classMapMojangToSpigot", "Ljava/util/Map;")
                visitInsn(Opcodes.ARETURN)
                visitMaxs(0, 0); visitEnd()
            }
            visitEnd()
        }.toByteArray()

        val mcVerStubBytes = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "taboolib/module/nms/MinecraftVersion", null, "java/lang/Object", null)
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "INSTANCE", "Ltaboolib/module/nms/MinecraftVersion;", null, null).visitEnd()
            visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "paperMapping", "Ltaboolib/module/nms/Mapping;", null, null).visitEnd()
            visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
                visitCode()
                visitTypeInsn(Opcodes.NEW, "taboolib/module/nms/MinecraftVersion")
                visitInsn(Opcodes.DUP)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "taboolib/module/nms/MinecraftVersion", "<init>", "()V", false)
                visitFieldInsn(Opcodes.PUTSTATIC, "taboolib/module/nms/MinecraftVersion", "INSTANCE", "Ltaboolib/module/nms/MinecraftVersion;")
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0); visitEnd()
            }
            visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitVarInsn(Opcodes.ALOAD, 0)
                visitTypeInsn(Opcodes.NEW, "taboolib/module/nms/Mapping")
                visitInsn(Opcodes.DUP)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "taboolib/module/nms/Mapping", "<init>", "()V", false)
                visitFieldInsn(Opcodes.PUTFIELD, "taboolib/module/nms/MinecraftVersion", "paperMapping", "Ltaboolib/module/nms/Mapping;")
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0); visitEnd()
            }
            visitMethod(Opcodes.ACC_PUBLIC, "getPaperMapping", "()Ltaboolib/module/nms/Mapping;", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitFieldInsn(Opcodes.GETFIELD, "taboolib/module/nms/MinecraftVersion", "paperMapping", "Ltaboolib/module/nms/Mapping;")
                visitInsn(Opcodes.ARETURN)
                visitMaxs(0, 0); visitEnd()
            }
            visitEnd()
        }.toByteArray()

        val pluginOverrides = mapOf(
            "taboolib.module.nms.Mapping" to mappingStubBytes,
            "taboolib.module.nms.MinecraftVersion" to mcVerStubBytes,
            "net.minecraft.server.v1_20_R3.EntityPlayer" to spigotEntityPlayerBytes,
        )

        val kernelUrls = listOf(
            File(repoRoot, "common/boot/build/classes/java/main"),
            File(repoRoot, "common/common-core/build/classes/java/main"),
            File(repoRoot, "common/common-util/build/classes/kotlin/main"),
            File(repoRoot, "common/common-util/build/classes/java/main"),
            File(repoRoot, "common/common-platform-api/build/classes/kotlin/main"),
            File(repoRoot, "common/common-platform-api/build/classes/java/main"),
            File(repoRoot, "common/common-light-plugin/build/classes/kotlin/main"),
            File(repoRoot, "common/common-dev/build/classes/kotlin/main"),
            File(repoRoot, "platform/platform-bukkit/build/classes/java/main"),
            File(repoRoot, "platform/platform-bukkit/build/classes/kotlin/main"),
            File(repoRoot, "platform/platform-bukkit/build/classes/java/main"),
        ).map { it.toURI().toURL() }.toTypedArray()

        val pluginUrls = listOf(
            File(repoRoot, "module/bukkit-nms/build/classes/kotlin/main"),
            File(repoRoot, "module/bukkit-nms/build/classes/java/main"),
            File(repoRoot, "module/bukkit-nms/build/resources/main"),
        ).map { it.toURI().toURL() }.toTypedArray()

        val kernelCl = object : URLClassLoader(kernelUrls, this::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name.startsWith("taboolib.")) {
                    synchronized(getClassLoadingLock(name)) {
                        val existing = findLoadedClass(name)
                        if (existing != null) return existing
                        val c = findClass(name)
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                return super.loadClass(name, resolve)
            }
        }
        val pluginCl = object : URLClassLoader(pluginUrls, kernelCl) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                val custom = pluginOverrides[name]
                if (custom != null) {
                    synchronized(getClassLoadingLock(name)) {
                        val existing = findLoadedClass(name)
                        if (existing != null) return existing
                        val c = defineClass(name, custom, 0, custom.size)
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                if (name.startsWith("taboolib.module.nms.")) {
                    synchronized(getClassLoadingLock(name)) {
                        val existing = findLoadedClass(name)
                        if (existing != null) return existing
                        val c = findClass(name)
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                return super.loadClass(name, resolve)
            }
        }

        kernelCl.use { kCl ->
            pluginCl.use { cl ->
                assertThrows(ClassNotFoundException::class.java) {
                    Class.forName("io.papermc.paper.pluginremap.reflect.PaperReflectionHolder", false, cl)
                }
                assertThrows(ClassNotFoundException::class.java) {
                    Class.forName("net.minecraft.server.level.ServerPlayer", false, cl)
                }

                val tabooLibCls = kCl.loadClass("taboolib.common.TabooLib")
                val globalFinderBefore = tabooLibCls.getMethod("getClassFinder").invoke(null)

                val bootCls = kCl.loadClass("taboolib.platform.BukkitRuntime")
                val desc = PluginDescriptionFile("SpigotNmsPlugin", "1.0.0", "com.spigotnms.Main")
                val dataDir = tempDir.resolve("spigotnms-data").toFile()
                val pluginJar = jarDirs(emptyList(), tempDir.resolve("spigotnms.jar").toFile())
                val mockPlugin = Proxy.newProxyInstance(cl, arrayOf(Plugin::class.java)) { _, m, _ ->
                    when (m.name) {
                        "getName" -> "SpigotNmsPlugin"
                        "getDescription" -> desc
                        "getDataFolder" -> dataDir
                        "getLogger" -> Logger.getLogger("SpigotNmsPlugin")
                        "isEnabled" -> true
                        else -> null
                    }
                } as Plugin

                val createM = bootCls.getMethod(
                    "createAndAttach",
                    Plugin::class.java, String::class.java, String::class.java,
                    File::class.java, File::class.java, ClassLoader::class.java, String::class.java
                )
                val session = createM.invoke(
                    null, mockPlugin, "SpigotNmsPlugin", "1.0.0",
                    dataDir, pluginJar, cl, "com.spigotnms"
                )
                val ctxObj = session.javaClass.getMethod("getContext").invoke(session)

                // 1. 断言 L2 全局 ClassFinder 未被篡改（零静态污染），仅当前上下文绑定了隔离 finder
                assertSame(globalFinderBefore, tabooLibCls.getMethod("getClassFinder").invoke(null),
                    "Shared mode MeteorReflection.initForContext must NOT mutate global L2 TabooLib.classFinder")
                val ctxCls = kCl.loadClass("taboolib.common.runtime.PluginContext")
                assertNotSame(globalFinderBefore, tabooLibCls.getMethod("getClassFinder", ctxCls).invoke(null, ctxObj),
                    "Session context must have its own scoped MeteorReflection ClassFinder")

                // 2. 在零 ThreadLocal 脱栈线程中，未经任何 ASM 织入的 RemapHelper -> ClassHelper.getClass 经 O(1) ClassValue 命中 ctx 解析 Mojang 名并拿到 Spigot EntityPlayer
                val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
                try {
                    val resolvedClasses = exec.submit<Array<Class<*>>> {
                        val remapHelperCls = cl.loadClass("taboolib.module.nms.remap.RemapHelper")
                        val remapHelperInst = remapHelperCls.getField("INSTANCE").get(null)
                        @Suppress("UNCHECKED_CAST")
                        remapHelperCls.getMethod("getParameterTypes", String::class.java)
                            .invoke(remapHelperInst, "(Lnet/minecraft/server/level/ServerPlayer;)V") as Array<Class<*>>
                    }.get(10, java.util.concurrent.TimeUnit.SECONDS)

                    assertEquals(1, resolvedClasses.size)
                    assertEquals(
                        "net.minecraft.server.v1_20_R3.EntityPlayer",
                        resolvedClasses[0].name,
                        "RemapHelper -> ClassHelper.getClass must map Mojang name to Spigot NMS class without PaperReflectionHolder"
                    )
                } finally {
                    exec.shutdownNow()
                }

                // 3. 断言卸载关闭后，上下文隔离 finder 已清理释放
                invokeReflectedLifeCycle(session, "DISABLE")
                assertSame(globalFinderBefore, tabooLibCls.getMethod("getClassFinder", ctxCls).invoke(null, ctxObj),
                    "Per-context ClassFinder must be released when PluginContext closes")
            }
        }
    }

    /**
     * 回归测试（第 13 轮理事会阻塞项 #53）：
     * 两个共享同一 L1 Reflex 的独立插件加载器定义完全同名的类（com.sameclass.SameNameAwake），
     * 但字节码与 @Awake(ENABLE) 方法名不同（onEnableAlpha vs onEnableBeta）。
     * 在插件 A 的扫描结果仍存活期间对插件 B 执行冷扫描，验证 ReflexClass.of(lc, input, false) 彻底避免全局
     * WeakCache 串染，两个会话各自只执行自己类的 @Awake 方法。
     */
    @Test
    fun testSharedModeColdScanIsolatesIdenticalClassNameAcrossPlugins(@TempDir tempDir: Path) {
        val sharedInternal = "com/sameclass/SameNameAwake"
        val sharedFqcn = "com.sameclass.SameNameAwake"

        fun generateSameNameClass(methodName: String, markerValue: String): ByteArray =
            ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
                visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, sharedInternal, null, "java/lang/Object", null)
                visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "CALLED", "Ljava/lang/String;", null, null).visitEnd()
                visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, methodName, "()V", null, null).apply {
                    visitAnnotation("Ltaboolib/common/platform/Awake;", true).apply {
                        visitEnum("value", "Ltaboolib/common/LifeCycle;", "ENABLE")
                        visitEnd()
                    }
                    visitCode()
                    visitLdcInsn(markerValue)
                    visitFieldInsn(Opcodes.PUTSTATIC, sharedInternal, "CALLED", "Ljava/lang/String;")
                    visitInsn(Opcodes.RETURN)
                    visitMaxs(0, 0)
                    visitEnd()
                }
                visitEnd()
            }.toByteArray()

        val jarA = tempDir.resolve("SameClassAlpha.jar").toFile()
        val jarB = tempDir.resolve("SameClassBeta.jar").toFile()
        JarOutputStream(FileOutputStream(jarA)).use { jos ->
            jos.putNextEntry(JarEntry("$sharedInternal.class"))
            jos.write(generateSameNameClass("onEnableAlpha", "ALPHA_ONLY"))
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(jarA, "META-INF/taboolib/index")
        JarOutputStream(FileOutputStream(jarB)).use { jos ->
            jos.putNextEntry(JarEntry("$sharedInternal.class"))
            jos.write(generateSameNameClass("onEnableBeta", "BETA_ONLY"))
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(jarB, "META-INF/taboolib/index")

        val clA = URLClassLoader(arrayOf(jarA.toURI().toURL()), this::class.java.classLoader)
        val clB = URLClassLoader(arrayOf(jarB.toURI().toURL()), this::class.java.classLoader)
        try {
            fun mockPlugin(cl: ClassLoader, name: String, dataDir: File): Plugin {
                val desc = PluginDescriptionFile(name, "1.0.0", "com.sameclass.Main")
                return Proxy.newProxyInstance(cl, arrayOf(Plugin::class.java)) { _, m, _ ->
                    when (m.name) {
                        "getName" -> name
                        "getDescription" -> desc
                        "getDataFolder" -> dataDir
                        "getLogger" -> Logger.getLogger(name)
                        "isEnabled" -> true
                        else -> null
                    }
                } as Plugin
            }

            val dataA = tempDir.resolve("same-a").toFile()
            val dataB = tempDir.resolve("same-b").toFile()
            val sessionA = BukkitRuntime.createAndAttach(
                mockPlugin(clA, "SameAlpha", dataA), "SameAlpha", "1.0.0",
                dataA, jarA, clA, "com.sameclass"
            )
            // 先完成 A 的冷扫描与 ENABLE，并保持 sessionA 与其扫描结果强引用存活
            sessionA.lifeCycle(LifeCycle.CONST)
            sessionA.lifeCycle(LifeCycle.INIT)
            sessionA.lifeCycle(LifeCycle.LOAD)
            sessionA.lifeCycle(LifeCycle.ENABLE)

            // 在 A 仍存活的同一时刻对 B 执行冷扫描与 ENABLE（此前 ReflexClass.of 默认 saving=true 会命中 A 的 onEnableAlpha 元数据导致 B 失败或串染！）
            val sessionB = BukkitRuntime.createAndAttach(
                mockPlugin(clB, "SameBeta", dataB), "SameBeta", "1.0.0",
                dataB, jarB, clB, "com.sameclass"
            )
            sessionB.lifeCycle(LifeCycle.CONST)
            sessionB.lifeCycle(LifeCycle.INIT)
            sessionB.lifeCycle(LifeCycle.LOAD)
            sessionB.lifeCycle(LifeCycle.ENABLE)

            val clsA = Class.forName(sharedFqcn, false, clA)
            val clsB = Class.forName(sharedFqcn, false, clB)
            assertNotSame(clsA, clsB, "Same-name classes must be defined by separate plugin classloaders")
            assertEquals("ALPHA_ONLY", clsA.getField("CALLED").get(null), "Plugin A must execute only its own onEnableAlpha")
            assertEquals("BETA_ONLY", clsB.getField("CALLED").get(null), "Plugin B must execute only its own onEnableBeta")
            assertFalse(
                org.tabooproject.reflex.ReflexClass.reflexClassCacheMap.containsKey(sharedFqcn),
                "Shared mode cold scan must NOT pollute global ReflexClass.reflexClassCacheMap"
            )

            sessionA.lifeCycle(LifeCycle.DISABLE)
            sessionB.lifeCycle(LifeCycle.DISABLE)
        } finally {
            clA.close()
            clB.close()
        }
    }

    /**
     * 回归测试（第 14 轮理事会阻塞项 #55）：
     * 构造按旧版 ProjectScannerKt 签名编译的字节码调用方（直接调用旧版默认参数合成方法
     * `getClasses$default(Ljava/net/URL;Ljava/lang/ClassLoader;ILjava/lang/Object;)Ljava/util/Map;`
     * 与旧版双参 `getClasses(Ljava/net/URL;Ljava/lang/ClassLoader;)Ljava/util/Map;`），
     * 不经重编译直接在新版 ProjectScannerKt 上链接执行，断言零 NoSuchMethodError 且返回正确类映射。
     */
    @Test
    fun testLegacyCompiledCallerInvokesProjectScannerGetClassesDefaultWithoutRecompile(@TempDir tempDir: Path) {
        val sampleInternal = "com/legacycompat/SampleLegacyClass"
        val sampleJar = tempDir.resolve("LegacyCompatSample.jar").toFile()
        val sampleBytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, sampleInternal, null, "java/lang/Object", null)
            visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()
        JarOutputStream(FileOutputStream(sampleJar)).use { jos ->
            jos.putNextEntry(JarEntry("$sampleInternal.class"))
            jos.write(sampleBytes)
            jos.closeEntry()
        }

        // 模拟按旧版 ProjectScanner.kt (`fun URL.getClasses(classLoader: ClassLoader = ...): Map<String, ReflexClass>`)
        // 编译得到的 Kotlin 字节码调用方：
        //   callDefault(url) -> ProjectScannerKt.getClasses$default(url, null, 1, null)
        //   callExplicit(url, cl) -> ProjectScannerKt.getClasses(url, cl)
        val callerInternal = "com/legacycompat/OldCompiledCaller"
        val callerBytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, callerInternal, null, "java/lang/Object", null)
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "callDefault", "(Ljava/net/URL;)Ljava/util/Map;", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitInsn(Opcodes.ACONST_NULL)
                visitInsn(Opcodes.ICONST_1)
                visitInsn(Opcodes.ACONST_NULL)
                visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "taboolib/common/io/ProjectScannerKt",
                    "getClasses\$default",
                    "(Ljava/net/URL;Ljava/lang/ClassLoader;ILjava/lang/Object;)Ljava/util/Map;",
                    false
                )
                visitInsn(Opcodes.ARETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitMethod(
                Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
                "callExplicit",
                "(Ljava/net/URL;Ljava/lang/ClassLoader;)Ljava/util/Map;",
                null,
                null
            ).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitVarInsn(Opcodes.ALOAD, 1)
                visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "taboolib/common/io/ProjectScannerKt",
                    "getClasses",
                    "(Ljava/net/URL;Ljava/lang/ClassLoader;)Ljava/util/Map;",
                    false
                )
                visitInsn(Opcodes.ARETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()

        val callerCl = object : URLClassLoader(arrayOf(sampleJar.toURI().toURL()), this::class.java.classLoader) {
            fun defineCaller(): Class<*> = defineClass("com.legacycompat.OldCompiledCaller", callerBytes, 0, callerBytes.size)
        }
        callerCl.use { cl ->
            val callerCls = cl.defineCaller()
            val jarUrl = sampleJar.toURI().toURL()

            @Suppress("UNCHECKED_CAST")
            val defaultMap = callerCls.getMethod("callDefault", java.net.URL::class.java)
                .invoke(null, jarUrl) as Map<String, *>
            assertTrue(
                defaultMap.containsKey("com.legacycompat.SampleLegacyClass"),
                "Old compiled caller using getClasses\$default(URL, ClassLoader, int, Object) must succeed without NoSuchMethodError"
            )

            @Suppress("UNCHECKED_CAST")
            val explicitMap = callerCls.getMethod("callExplicit", java.net.URL::class.java, ClassLoader::class.java)
                .invoke(null, jarUrl, cl) as Map<String, *>
            assertTrue(
                explicitMap.containsKey("com.legacycompat.SampleLegacyClass"),
                "Old compiled caller using getClasses(URL, ClassLoader) must succeed"
            )
        }
    }

    /**
     * 回归测试：
     * 模拟同类名插件热重载（A.onDisable/close -> B.attach/enable），同时存在共享同一 L1 Reflex 的无关兄弟插件 C：
     * 1. 插件 A 对 com.hotreload.SameWorker 调用运行期 Reflex invokeMethod（默认 saving=true）；
     * 2. 兄弟插件 C 对 com.sibling.SiblingWorker 调用 invokeMethod，同样进入缓存；
     * 3. 强引用保持 A 的旧 ReflexClass 元数据存活（杜绝依赖 GC 巧合），卸载插件 A（触发 ctx.close -> Reflex.evict）；
     * 4. 新加载器加载插件 B 同名类 com.hotreload.SameWorker（greet() 返回 "FROM_B"），调用 invokeMethod：
     *    断言准确落到 B 的方法返回 "FROM_B"（不抛 IllegalArgumentException: object is not an instance of declaring class），
     *    且兄弟插件 C 的缓存条目完整保留未被误删。
     */
    @Test
    fun testHotReloadSameClassNameEvictsReflexCacheAndPreservesSiblingPlugin(@TempDir tempDir: Path) {
        val hotInternal = "com/hotreload/SameWorker"
        val hotFqcn = "com.hotreload.SameWorker"
        val sibInternal = "com/sibling/SiblingWorker"
        val sibFqcn = "com.sibling.SiblingWorker"

        fun generateWorkerClass(internalName: String, methodName: String, returnValue: String): ByteArray =
            ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
                visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
                visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                    visitCode()
                    visitVarInsn(Opcodes.ALOAD, 0)
                    visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                    visitInsn(Opcodes.RETURN)
                    visitMaxs(0, 0)
                    visitEnd()
                }
                visitMethod(Opcodes.ACC_PUBLIC, methodName, "()Ljava/lang/String;", null, null).apply {
                    visitCode()
                    visitLdcInsn(returnValue)
                    visitInsn(Opcodes.ARETURN)
                    visitMaxs(0, 0)
                    visitEnd()
                }
                visitEnd()
            }.toByteArray()

        val jarA = tempDir.resolve("HotReloadA.jar").toFile()
        val jarB = tempDir.resolve("HotReloadB.jar").toFile()
        val jarC = tempDir.resolve("SiblingC.jar").toFile()
        JarOutputStream(FileOutputStream(jarA)).use { jos ->
            jos.putNextEntry(JarEntry("$hotInternal.class"))
            jos.write(generateWorkerClass(hotInternal, "greet", "FROM_A"))
            jos.closeEntry()
        }
        JarOutputStream(FileOutputStream(jarB)).use { jos ->
            jos.putNextEntry(JarEntry("$hotInternal.class"))
            jos.write(generateWorkerClass(hotInternal, "greet", "FROM_B"))
            jos.closeEntry()
        }
        JarOutputStream(FileOutputStream(jarC)).use { jos ->
            jos.putNextEntry(JarEntry("$sibInternal.class"))
            jos.write(generateWorkerClass(sibInternal, "ping", "PONG_C"))
            jos.closeEntry()
        }

        fun mockPlugin(cl: ClassLoader, name: String, dataDir: File): Plugin {
            val desc = PluginDescriptionFile(name, "1.0.0", "com.hotreload.Main")
            return Proxy.newProxyInstance(cl, arrayOf(Plugin::class.java)) { _, m, _ ->
                when (m.name) {
                    "getName" -> name
                    "getDescription" -> desc
                    "getDataFolder" -> dataDir
                    "getLogger" -> Logger.getLogger(name)
                    "isEnabled" -> true
                    else -> null
                }
            } as Plugin
        }

        val clA = URLClassLoader(arrayOf(jarA.toURI().toURL()), this::class.java.classLoader)
        val clB = URLClassLoader(arrayOf(jarB.toURI().toURL()), this::class.java.classLoader)
        val clC = URLClassLoader(arrayOf(jarC.toURI().toURL()), this::class.java.classLoader)
        try {
            val dataA = tempDir.resolve("hot-a").toFile()
            val dataB = tempDir.resolve("hot-b").toFile()
            val dataC = tempDir.resolve("sib-c").toFile()

            val sessionA = BukkitRuntime.createAndAttach(
                mockPlugin(clA, "HotPlugin", dataA), "HotPlugin", "1.0.0",
                dataA, jarA, clA, "com.hotreload"
            )
            val sessionC = BukkitRuntime.createAndAttach(
                mockPlugin(clC, "SiblingPlugin", dataC), "SiblingPlugin", "1.0.0",
                dataC, jarC, clC, "com.sibling"
            )

            // 1. 插件 A 与兄弟插件 C 均走运行期 Reflex.invokeMethod（默认 saving=true -> 写入 ReflexClass.reflexClassCache 含强引用 LRU）
            val clsA = Class.forName(hotFqcn, true, clA)
            val instA = clsA.getDeclaredConstructor().newInstance()
            assertEquals("FROM_A", with(org.tabooproject.reflex.Reflex) { instA.invokeMethod<String>("greet") })
            // 显式强引用保持 A 的旧 ReflexClass 元数据存活，证明不是靠 GC 碰巧通过！
            val aliveMetaA = org.tabooproject.reflex.ReflexClass.of(clsA)
            assertSame(clsA, aliveMetaA.toClass())

            val clsC = Class.forName(sibFqcn, true, clC)
            val instC = clsC.getDeclaredConstructor().newInstance()
            assertEquals("PONG_C", with(org.tabooproject.reflex.Reflex) { instC.invokeMethod<String>("ping") })
            val metaCBefore = org.tabooproject.reflex.ReflexClass.of(clsC)

            // 2. 卸载插件 A（触发 ctx.close() -> Reflex.evict）
            sessionA.lifeCycle(LifeCycle.DISABLE)

            // 3. 在 aliveMetaA 仍强引用存活期间热加载同名插件 B 并调用 invokeMethod
            val sessionB = BukkitRuntime.createAndAttach(
                mockPlugin(clB, "HotPlugin", dataB), "HotPlugin", "1.0.0",
                dataB, jarB, clB, "com.hotreload"
            )
            val clsB = Class.forName(hotFqcn, true, clB)
            val instB = clsB.getDeclaredConstructor().newInstance()
            assertNotSame(clsA, clsB)
            assertEquals(
                "FROM_B",
                with(org.tabooproject.reflex.Reflex) { instB.invokeMethod<String>("greet") },
                "Hot-reloaded plugin B must invoke its own method instead of hitting stale cached ReflexClass from A"
            )
            val metaB = org.tabooproject.reflex.ReflexClass.of(clsB)
            assertNotSame(aliveMetaA, metaB, "Plugin B must build fresh ReflexClass metadata")
            assertSame(clsB, metaB.toClass())

            // 4. 兄弟插件 C 的 ReflexClass 缓存未被误驱逐
            assertSame(
                metaCBefore,
                org.tabooproject.reflex.ReflexClass.of(clsC),
                "Unloading plugin A must NOT evict unrelated sibling plugin C from ReflexClass cache"
            )
            assertEquals("PONG_C", with(org.tabooproject.reflex.Reflex) { instC.invokeMethod<String>("ping") })

            sessionB.lifeCycle(LifeCycle.DISABLE)
            sessionC.lifeCycle(LifeCycle.DISABLE)
        } finally {
            clA.close()
            clB.close()
            clC.close()
        }
    }

    /**
     * 回归测试：
     * 对真实 reflex-1.2.7.jar + analyser-1.2.7.jar + kotlin-stdlib 执行纯 L1 重定位（零字节码补丁，原生 ClassValue 隔离）：
     * 1. 在共享同一 L1 加载器的前提下，让两个独立插件 A 与 B **同时保持启用存活**，且定义完全同名类 com.concurrent.SameWorker
     *    （A.greet() -> "FROM_A"、B.greet() -> "FROM_B"）；
     * 2. 在 A、B 同时存活期间交替调用真实重定位后 L1 Reflex.Companion.invokeMethod("greet")：
     *    A -> "FROM_A"、B -> "FROM_B"、A -> "FROM_A"、B -> "FROM_B"，断言零串染、零 IllegalArgumentException；
     * 3. 断言 ReflexClass.of(clsA) 与 ReflexClass.of(clsB) 各自命中 ClassValue 缓存且实例严格隔离（metaA !== metaB）；
     * 4. 断言 ReflexClass.clearReflexClassCache() 正常刷新 ClassValue 缓存。
     */
    @Test
    fun testSimultaneousSameClassNamePluginsIsolatedViaL1ReflexClassValue(@TempDir tempDir: Path) {
        val reflexRaw = File(org.tabooproject.reflex.Reflex::class.java.protectionDomain.codeSource.location.toURI())
        val analyserRaw = File(org.tabooproject.reflex.ClassAnalyser::class.java.protectionDomain.codeSource.location.toURI())
        val kotlinStdlibRaw = File(kotlin.Unit::class.java.protectionDomain.codeSource.location.toURI())
        val asmRaw = File(org.objectweb.asm.ClassReader::class.java.protectionDomain.codeSource.location.toURI())
        assertTrue(reflexRaw.isFile, "Expected real reflex JAR on test classpath: $reflexRaw")
        assertTrue(analyserRaw.isFile, "Expected real analyser JAR on test classpath: $analyserRaw")
        assertTrue(kotlinStdlibRaw.isFile, "Expected real kotlin-stdlib JAR on test classpath: $kotlinStdlibRaw")
        assertTrue(asmRaw.isFile, "Expected real asm JAR on test classpath: $asmRaw")

        // 校验 Reflex 1.2.7 原生多类加载器隔离与驱逐 API 就绪
        assertNotNull(org.tabooproject.reflex.Reflex::class.java.getMethod("evict", Array<ClassLoader>::class.java))
        assertNotNull(
            org.tabooproject.reflex.ReflexClass.Companion::class.java.getMethod(
                "of", Class::class.java, org.tabooproject.reflex.AnalyseMode::class.java, Boolean::class.javaPrimitiveType
            )
        )
        assertNotNull(org.tabooproject.reflex.ReflexClass.Companion::class.java.getMethod("clearReflexClassCache"))

        // 走生产纯共享依赖重定位入口（Reflex 1.2.7 原生 ClassValue，零运行时字节码补丁）
        val reflexDep = tempDir.resolve("reflex-dep.jar").toFile()
        val analyserDep = tempDir.resolve("analyser-dep.jar").toFile()
        val kotlinDep = tempDir.resolve("kotlin-dep.jar").toFile()
        val asmDep = tempDir.resolve("asm-dep.jar").toFile()
        JarRelocator.relocateDeps(reflexRaw, reflexDep)
        JarRelocator.relocateDeps(analyserRaw, analyserDep)
        JarRelocator.relocateDeps(kotlinStdlibRaw, kotlinDep)
        JarRelocator.relocateDeps(asmRaw, asmDep)

        // 构造两个完全同名但实现不同的插件业务类 com.concurrent.SameWorker
        val workerInternal = "com/concurrent/SameWorker"
        val workerFqcn = "com.concurrent.SameWorker"
        fun generateWorker(result: String): ByteArray = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, workerInternal, null, "java/lang/Object", null)
            visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitMethod(Opcodes.ACC_PUBLIC, "greet", "()Ljava/lang/String;", null, null).apply {
                visitCode()
                visitLdcInsn(result)
                visitInsn(Opcodes.ARETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()

        val jarA = tempDir.resolve("ConcurrentA.jar").toFile()
        val jarB = tempDir.resolve("ConcurrentB.jar").toFile()
        JarOutputStream(FileOutputStream(jarA)).use { jos ->
            jos.putNextEntry(JarEntry("$workerInternal.class"))
            jos.write(generateWorker("FROM_A"))
            jos.closeEntry()
        }
        JarOutputStream(FileOutputStream(jarB)).use { jos ->
            jos.putNextEntry(JarEntry("$workerInternal.class"))
            jos.write(generateWorker("FROM_B"))
            jos.closeEntry()
        }

        val depCl = URLClassLoader(
            arrayOf(reflexDep.toURI().toURL(), analyserDep.toURI().toURL(), kotlinDep.toURI().toURL(), asmDep.toURI().toURL()),
            this::class.java.classLoader
        )
        val clA = URLClassLoader(arrayOf(jarA.toURI().toURL()), depCl)
        val clB = URLClassLoader(arrayOf(jarB.toURI().toURL()), depCl)
        try {
            val depReflexPkg = "${ModuleLoader.DEPS_PACKAGE}.org.tabooproject.reflex"
            val analyseModeCls = Class.forName("$depReflexPkg.AnalyseMode", true, depCl)
            val analyseModeCompanion = analyseModeCls.getField("Companion").get(null)
            val modeReflection = analyseModeCompanion.javaClass.getMethod("getDefault").invoke(analyseModeCompanion)
            val reflexCls = Class.forName("$depReflexPkg.Reflex", true, depCl)
            val reflexCompanion = reflexCls.getField("Companion").get(null)
            val invokeMethod = reflexCompanion.javaClass.getMethod(
                "invokeMethod",
                Any::class.java,
                String::class.java,
                Array<Any>::class.java,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                analyseModeCls
            )
            val reflexClassCls = Class.forName("$depReflexPkg.ReflexClass", true, depCl)
            val rcCompanion = reflexClassCls.getField("Companion").get(null)
            val ofClass = rcCompanion.javaClass.getMethod("of", Class::class.java)
            val clearCache = rcCompanion.javaClass.getMethod("clearReflexClassCache")

            // 两个插件同时加载并保持存活（都不卸载）
            val clsA = Class.forName(workerFqcn, true, clA)
            val clsB = Class.forName(workerFqcn, true, clB)
            assertNotSame(clsA, clsB)
            val instA = clsA.getDeclaredConstructor().newInstance()
            val instB = clsB.getDeclaredConstructor().newInstance()

            // 在 A、B 同时存活期间交替执行 Reflex.invokeMethod("greet")
            assertEquals("FROM_A", invokeMethod.invoke(reflexCompanion, instA, "greet", emptyArray<Any>(), false, true, false, modeReflection))
            assertEquals("FROM_B", invokeMethod.invoke(reflexCompanion, instB, "greet", emptyArray<Any>(), false, true, false, modeReflection))
            assertEquals("FROM_A", invokeMethod.invoke(reflexCompanion, instA, "greet", emptyArray<Any>(), false, true, false, modeReflection))
            assertEquals("FROM_B", invokeMethod.invoke(reflexCompanion, instB, "greet", emptyArray<Any>(), false, true, false, modeReflection))

            // 校验按 Class<?> 身份独立缓存且命中缓存
            val metaA1 = ofClass.invoke(rcCompanion, clsA)
            val metaA2 = ofClass.invoke(rcCompanion, clsA)
            val metaB1 = ofClass.invoke(rcCompanion, clsB)
            val metaB2 = ofClass.invoke(rcCompanion, clsB)
            assertSame(metaA1, metaA2, "ClassValue cache must hit for same Class<?> A")
            assertSame(metaB1, metaB2, "ClassValue cache must hit for same Class<?> B")
            assertNotSame(metaA1, metaB1, "Simultaneous plugins with identical class name must NEVER share ReflexClass metadata")

            // 校验 clearReflexClassCache() 正常刷新 ClassValue 缓存
            clearCache.invoke(rcCompanion)
            val metaAAfterClear = ofClass.invoke(rcCompanion, clsA)
            assertNotSame(metaA1, metaAAfterClear, "clearReflexClassCache() must invalidate ClassValue cache")
            assertEquals("FROM_A", invokeMethod.invoke(reflexCompanion, instA, "greet", emptyArray<Any>(), false, true, false, modeReflection))
            assertEquals("FROM_B", invokeMethod.invoke(reflexCompanion, instB, "greet", emptyArray<Any>(), false, true, false, modeReflection))
        } finally {
            clA.close()
            clB.close()
            depCl.close()
        }
    }

    /**
     * 回归测试（第 18 轮理事会阻塞项 #67）：
     * 验证 ProjectScanner 冷扫描 Multi-Release JAR 时按当前 JVM 有效版本为每个二进制类名只扫描一次：
     * 1. 基础类 com/mrscan/VersionedAwake 无 @Awake 注解；
     * 2. META-INF/versions/9/com/mrscan/VersionedAwake 声明 @Awake(LifeCycle.ENABLE)（递增 CALLED_COUNT 并写入 "JAVA9_ONLY"）；
     * 3. 启动共享模式会话执行 CONST -> INIT -> LOAD -> ENABLE 后断言：
     *    - runningClassMap 不含任何 "META-INF.*" 伪类名；
     *    - 仅在版本化类中声明的 @Awake 恰好执行 1 次（CALLED_COUNT == 1，MARKER == "JAVA9_ONLY"）。
     */
    @Test
    fun testSharedModeColdScanMultiReleaseJarRunsVersionedOnlyAwakeOnce(@TempDir tempDir: Path) {
        val targetInternal = "com/mrscan/VersionedAwake"
        val targetFqcn = "com.mrscan.VersionedAwake"

        // Java 8 基础版：无 @Awake
        val baseBytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, targetInternal, null, "java/lang/Object", null)
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "CALLED_COUNT", "I", null, 0).visitEnd()
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "MARKER", "Ljava/lang/String;", null, null).visitEnd()
            visitEnd()
        }.toByteArray()

        // Java 9 版本版：声明 @Awake(LifeCycle.ENABLE) onEnable()，递增 CALLED_COUNT 并设置 MARKER = "JAVA9_ONLY"
        val java9Bytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, targetInternal, null, "java/lang/Object", null)
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "CALLED_COUNT", "I", null, 0).visitEnd()
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "MARKER", "Ljava/lang/String;", null, null).visitEnd()
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "onEnable", "()V", null, null).apply {
                visitAnnotation("Ltaboolib/common/platform/Awake;", true).apply {
                    visitEnum("value", "Ltaboolib/common/LifeCycle;", "ENABLE")
                    visitEnd()
                }
                visitCode()
                visitFieldInsn(Opcodes.GETSTATIC, targetInternal, "CALLED_COUNT", "I")
                visitInsn(Opcodes.ICONST_1)
                visitInsn(Opcodes.IADD)
                visitFieldInsn(Opcodes.PUTSTATIC, targetInternal, "CALLED_COUNT", "I")
                visitLdcInsn("JAVA9_ONLY")
                visitFieldInsn(Opcodes.PUTSTATIC, targetInternal, "MARKER", "Ljava/lang/String;")
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()

        val mrPluginJar = tempDir.resolve("MrAwakePlugin.jar").toFile()
        JarOutputStream(FileOutputStream(mrPluginJar)).use { jos ->
            jos.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
            jos.write("Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
            jos.putNextEntry(JarEntry("$targetInternal.class"))
            jos.write(baseBytes)
            jos.closeEntry()
            jos.putNextEntry(JarEntry("META-INF/versions/9/$targetInternal.class"))
            jos.write(java9Bytes)
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(mrPluginJar, "META-INF/taboolib/index")

        val pluginCl = URLClassLoader(arrayOf(mrPluginJar.toURI().toURL()), this::class.java.classLoader)
        try {
            val desc = PluginDescriptionFile("MrAwakePlugin", "1.0.0", "com.mrscan.Main")
            val dataDir = tempDir.resolve("mrscan-data").toFile()
            val mockPlugin = Proxy.newProxyInstance(pluginCl, arrayOf(Plugin::class.java)) { _, m, _ ->
                when (m.name) {
                    "getName" -> "MrAwakePlugin"
                    "getDescription" -> desc
                    "getDataFolder" -> dataDir
                    "getLogger" -> Logger.getLogger("MrAwakePlugin")
                    "isEnabled" -> true
                    else -> null
                }
            } as Plugin

            val session = BukkitRuntime.createAndAttach(
                mockPlugin, "MrAwakePlugin", "1.0.0",
                dataDir, mrPluginJar, pluginCl, "com.mrscan"
            )
            session.lifeCycle(LifeCycle.CONST)
            session.lifeCycle(LifeCycle.INIT)
            session.lifeCycle(LifeCycle.LOAD)
            session.lifeCycle(LifeCycle.ENABLE)

            val scannedMap = taboolib.common.io.getRunningClassMap(session.context)
            assertTrue(scannedMap.containsKey(targetFqcn), "Scanned map must contain true binary class name $targetFqcn")
            assertTrue(
                scannedMap.keys.none { it.startsWith("META-INF.") },
                "Scanned map must NOT register bogus META-INF.versions.* entries, got: ${scannedMap.keys}"
            )

            val loadedCls = Class.forName(targetFqcn, false, pluginCl)
            assertEquals(1, loadedCls.getField("CALLED_COUNT").getInt(null),
                "Versioned-only @Awake(ENABLE) must execute exactly once")
            assertEquals("JAVA9_ONLY", loadedCls.getField("MARKER").get(null),
                "Versioned-only @Awake(ENABLE) must run the Java 9 versioned bytecode")

            session.lifeCycle(LifeCycle.DISABLE)
        } finally {
            pluginCl.close()
        }
    }

    /**
     * 回归测试（第 19 轮理事会阻塞项 #70）：
     * 验证扫描层（ProjectScanner）与平台注入层（PlatformFactory）两层 BinaryCache 共用
     * `BinaryCache.scanRuntimeTag()`（含扫描格式版本 + 有效 MR-JAR JVM 主版本）：
     * 1. 保留修复前旧缓存（扫描缓存仅有基础 Java 8 无 @Awake 类，注入缓存为空列表，版本号不含 scanRuntimeTag），
     *    不删除缓存直接温启动 -> 两层旧缓存自动失效重建，版本化 @Awake(ENABLE) 恰好执行 1 次；
     * 2. 再模拟 JVM 版本升级（两层缓存 .sha1 停留在旧 JVM 版本 `scan-mr1-jvm8` + 空/基础旧内容），
     *    不删除缓存再次启动 -> 两层缓存再次自动失效重建，版本化 @Awake(ENABLE) 仍恰好执行 1 次。
     */
    @Test
    fun testWarmUpgradeWithPreFixAndOlderJvmScanInjectCachesRunsVersionedAwakeOnce(@TempDir tempDir: Path) {
        val targetInternal = "com/mrwarm/VersionedWarmAwake"
        val targetFqcn = "com.mrwarm.VersionedWarmAwake"

        val baseBytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, targetInternal, null, "java/lang/Object", null)
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "CALLED_COUNT", "I", null, 0).visitEnd()
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "MARKER", "Ljava/lang/String;", null, null).visitEnd()
            visitEnd()
        }.toByteArray()

        val java9Bytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, targetInternal, null, "java/lang/Object", null)
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "CALLED_COUNT", "I", null, 0).visitEnd()
            visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "MARKER", "Ljava/lang/String;", null, null).visitEnd()
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "onEnable", "()V", null, null).apply {
                visitAnnotation("Ltaboolib/common/platform/Awake;", true).apply {
                    visitEnum("value", "Ltaboolib/common/LifeCycle;", "ENABLE")
                    visitEnd()
                }
                visitCode()
                visitFieldInsn(Opcodes.GETSTATIC, targetInternal, "CALLED_COUNT", "I")
                visitInsn(Opcodes.ICONST_1)
                visitInsn(Opcodes.IADD)
                visitFieldInsn(Opcodes.PUTSTATIC, targetInternal, "CALLED_COUNT", "I")
                visitLdcInsn("WARM_JAVA9_OK")
                visitFieldInsn(Opcodes.PUTSTATIC, targetInternal, "MARKER", "Ljava/lang/String;")
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()

        val mrPluginJar = tempDir.resolve("MrWarmUpgradePlugin.jar").toFile()
        JarOutputStream(FileOutputStream(mrPluginJar)).use { jos ->
            jos.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
            jos.write("Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
            jos.putNextEntry(JarEntry("$targetInternal.class"))
            jos.write(baseBytes)
            jos.closeEntry()
            jos.putNextEntry(JarEntry("META-INF/versions/9/$targetInternal.class"))
            jos.write(java9Bytes)
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(mrPluginJar, "META-INF/taboolib/index")

        val scanCacheName = "${mrPluginJar.nameWithoutExtension}-${mrPluginJar.absolutePath.digest().take(8)}"
        val jarDigest = mrPluginJar.digest()
        val staleBaseOnlyScanBytes = org.tabooproject.reflex.ReflexClassMap.serializeToBytes(
            mapOf(
                targetFqcn to org.tabooproject.reflex.ReflexClass.of(
                    org.tabooproject.reflex.LazyClass.of(targetFqcn) { Class.forName(targetFqcn, false, this::class.java.classLoader) },
                    java.io.ByteArrayInputStream(baseBytes),
                    false
                )
            )
        )
        // 空注入缓存（0 个 AwakeClass：若温启动误命中将彻底漏掉 @Awake 回调）
        val emptyInjectCacheBytes = org.tabooproject.reflex.serializer.BinaryWriter().apply {
            writeList(emptyList<taboolib.common.platform.AwakeClass>())
        }.toByteArray()

        fun mockPlugin(cl: ClassLoader, dataDir: File): Plugin {
            val desc = PluginDescriptionFile("MrWarmPlugin", "1.0.0", "com.mrwarm.Main")
            return Proxy.newProxyInstance(cl, arrayOf(Plugin::class.java)) { _, m, _ ->
                when (m.name) {
                    "getName" -> "MrWarmPlugin"
                    "getDescription" -> desc
                    "getDataFolder" -> dataDir
                    "getLogger" -> Logger.getLogger("MrWarmPlugin")
                    "isEnabled" -> true
                    else -> null
                }
            } as Plugin
        }

        var injectCacheName: String? = null
        assertFalse(taboolib.common.io.isDevelopmentMode, "BinaryCache warm-upgrade test requires isDevelopmentMode == false")
        try {
            // 场景 1：预置修复前旧缓存（无 scanRuntimeTag），不删缓存直接温启动
            val cl1 = URLClassLoader(arrayOf(mrPluginJar.toURI().toURL()), this::class.java.classLoader)
            try {
                val dataDir1 = tempDir.resolve("mrwarm-data-1").toFile()
                val session1 = BukkitRuntime.createAndAttach(
                    mockPlugin(cl1, dataDir1), "MrWarmPlugin", "1.0.0",
                    dataDir1, mrPluginJar, cl1, "com.mrwarm"
                )
                injectCacheName = "inject/platform-${BinaryCache.cacheIdFor(session1.context)}"

                // 写入修复前格式的两层陈旧缓存（扫描层仅基础 Java 8 类 + 注入层空列表）
                BinaryCache.save(scanCacheName, jarDigest, staleBaseOnlyScanBytes)
                BinaryCache.save(injectCacheName, "${taboolib.boot.Environment.version()}:$jarDigest", emptyInjectCacheBytes)

                // 不删除缓存直接启动完整生命周期
                session1.lifeCycle(LifeCycle.CONST)
                session1.lifeCycle(LifeCycle.INIT)
                session1.lifeCycle(LifeCycle.LOAD)
                session1.lifeCycle(LifeCycle.ENABLE)

                val cls1 = Class.forName(targetFqcn, false, cl1)
                assertEquals(1, cls1.getField("CALLED_COUNT").getInt(null),
                    "Pre-fix stale scan/inject caches must be ignored by compile-time ClassIndex so versioned @Awake runs once")
                assertEquals("WARM_JAVA9_OK", cls1.getField("MARKER").get(null))

                // 显式验证 ProjectScanner.getRunningClassMap 仍会按 scanRuntimeTag 刷新旧扫描缓存
                taboolib.common.io.getRunningClassMap(session1.context)
                val scanMeta = BinaryCache.getCacheFile().resolve("binary/$scanCacheName.cache.sha1").readText()
                assertTrue(scanMeta.endsWith(":${BinaryCache.scanRuntimeTag()}"), "Scan cache version must include scanRuntimeTag: $scanMeta")

                session1.lifeCycle(LifeCycle.DISABLE)
            } finally {
                cl1.close()
            }

            // 场景 2：模拟 JVM 升级（两层旧缓存停留在旧 JVM 版本 scan-mr1-jvm8 + 陈旧内容），不删缓存再次启动
            BinaryCache.save(scanCacheName, "$jarDigest:${BinaryCache.SCAN_FORMAT_VERSION}-jvm8", staleBaseOnlyScanBytes)
            BinaryCache.save(
                injectCacheName!!,
                "${taboolib.boot.Environment.version()}:$jarDigest:${BinaryCache.SCAN_FORMAT_VERSION}-jvm8",
                emptyInjectCacheBytes
            )
            val cl2 = URLClassLoader(arrayOf(mrPluginJar.toURI().toURL()), this::class.java.classLoader)
            try {
                val dataDir2 = tempDir.resolve("mrwarm-data-2").toFile()
                val session2 = BukkitRuntime.createAndAttach(
                    mockPlugin(cl2, dataDir2), "MrWarmPlugin", "1.0.0",
                    dataDir2, mrPluginJar, cl2, "com.mrwarm"
                )
                session2.lifeCycle(LifeCycle.CONST)
                session2.lifeCycle(LifeCycle.INIT)
                session2.lifeCycle(LifeCycle.LOAD)
                session2.lifeCycle(LifeCycle.ENABLE)

                val cls2 = Class.forName(targetFqcn, false, cl2)
                assertEquals(1, cls2.getField("CALLED_COUNT").getInt(null),
                    "Older-JVM MR scan/inject caches must auto-invalidate after JVM upgrade so versioned @Awake runs once")
                assertEquals("WARM_JAVA9_OK", cls2.getField("MARKER").get(null))
                session2.lifeCycle(LifeCycle.DISABLE)
            } finally {
                cl2.close()
            }
        } finally {
            BinaryCache.drop(scanCacheName)
            injectCacheName?.let { BinaryCache.drop(it) }
        }
    }

    private fun findTabooLibRoot(): File {
        var cur: File? = File(".").canonicalFile
        while (cur != null) {
            if (File(cur, "common/common-core/build/classes/java/main").isDirectory) return cur
            if (File(cur, "TabooLib/common/common-core/build/classes/java/main").isDirectory) return File(cur, "TabooLib")
            cur = cur.parentFile
        }
        throw IllegalStateException("Cannot locate TabooLib root from ${File(".").canonicalPath}")
    }

    private fun jarDirs(dirs: List<File>, outJar: File): File {
        val seen = mutableSetOf<String>()
        JarOutputStream(FileOutputStream(outJar)).use { jos ->
            dirs.filter { it.isDirectory }.forEach { root ->
                root.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = root.toPath().relativize(f.toPath()).toString().replace('\\', '/')
                    if (seen.add(rel)) {
                        jos.putNextEntry(JarEntry(rel))
                        jos.write(f.readBytes())
                        jos.closeEntry()
                    }
                }
            }
        }
        return outJar
    }

    private fun runAndUnloadShellInIsolatedFrame(
        jarFile: File,
        shellClassName: String,
        pluginId: String,
        dataFolder: File,
        serverParent: ClassLoader,
    ): WeakReference<ClassLoader> {
        val cl = MockPaperPluginClassLoader(arrayOf(jarFile.toURI().toURL()), serverParent)
        val plugin = instantiateTestShell(cl, shellClassName, jarFile, pluginId, "1.0.0", dataFolder)
        plugin.onLoad()
        plugin.onEnable()
        plugin.onDisable()
        cl.close()
        return WeakReference(cl)
    }

    private fun instantiateTestShell(
        pluginCl: MockPaperPluginClassLoader,
        shellClassName: String,
        jarFile: File,
        pluginId: String,
        version: String,
        dataFolder: File,
    ): JavaPlugin {
        val cls = pluginCl.loadClass(shellClassName)
        val desc = PluginDescriptionFile(pluginId, version, shellClassName)
        val mockServer = Proxy.newProxyInstance(
            JavaPlugin::class.java.classLoader,
            arrayOf(org.bukkit.Server::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getLogger" -> Logger.getLogger("TestServer")
                "getName" -> "TestServer"
                "getVersion" -> "1.21.4-test"
                "getBukkitVersion" -> "1.21.4-R0.1-SNAPSHOT"
                else -> null
            }
        } as org.bukkit.Server
        @Suppress("DEPRECATION")
        val pluginLoader = JavaPluginLoader(mockServer)
        val protectedCtor = cls.getDeclaredConstructor(
            JavaPluginLoader::class.java,
            PluginDescriptionFile::class.java,
            File::class.java,
            File::class.java
        )
        protectedCtor.isAccessible = true
        return protectedCtor.newInstance(pluginLoader, desc, dataFolder, jarFile) as JavaPlugin
    }

    private fun buildEnvProperties(repoRoot: File, repoDir: File, libDir: File, cacheDir: File): String {
        val coreJar = System.getProperty("taboolib.test.coreJar")?.let { File(it) }?.takeIf { it.isFile }
            ?: File(repoRoot, "common/common-core/build/libs").listFiles()
                ?.firstOrNull { it.name.endsWith(".jar") && !it.name.endsWith("-sources.jar") && !it.name.endsWith("-plain.jar") }
            ?: error("Missing :common:common-core shadowJar in ${File(repoRoot, "common/common-core/build/libs")}")
        val repoUri = repoDir.toURI().toString()
        fun esc(f: File) = f.absolutePath.replace("\\", "/")
        return buildString {
            append("core-jar=").append(esc(coreJar)).append('\n')
            append("repo-taboolib=").append(repoUri).append('\n')
            append("repo-central=").append(repoUri).append('\n')
            append("file-libs=").append(esc(libDir)).append('\n')
            append("cache-dir=").append(esc(cacheDir)).append('\n')
        }
    }

    private fun populateMockMavenRepo(repoRoot: File, repoDir: File, workDir: Path) {
        fun putArtifact(group: String, artifact: String, version: String, bytes: ByteArray) {
            val dir = File(repoDir, "${group.replace('.', '/')}/$artifact/$version")
            dir.mkdirs()
            val jar = File(dir, "$artifact-$version.jar")
            jar.writeBytes(bytes)
            File(dir, "$artifact-$version.jar.sha1").writeText(Artifact.sha1(bytes), StandardCharsets.UTF_8)
        }
        val emptyJarBytes = java.io.ByteArrayOutputStream().apply {
            JarOutputStream(this).use { jos ->
                jos.putNextEntry(JarEntry("stub.txt"))
                jos.write("ok".toByteArray(StandardCharsets.UTF_8))
                jos.closeEntry()
            }
        }.toByteArray()

        // 1. DepPool bootstrap stubs + Kotlin stubs
        for (dep in ModuleLoader.BOOTSTRAP_DEPS) {
            putArtifact(dep[0], dep[1], dep[2], emptyJarBytes)
        }
        putArtifact("org.jetbrains.kotlin", "kotlin-stdlib", "1.8.22", emptyJarBytes)
        putArtifact("org.jetbrains.kotlin", "kotlin-stdlib-jdk8", "1.8.22", emptyJarBytes)

        // 2. Core L2 modules: common-core carries real PlatformProvider/PlatformSession/PluginContext; platform-bukkit carries MockBukkitProvider SPI
        val commonCoreDir = File(repoRoot, "common/common-core/build/classes/java/main")
        val commonBootDir = File(repoRoot, "common/boot/build/classes/java/main")
        val commonCoreJar = jarDirs(listOf(commonBootDir, commonCoreDir), workDir.resolve("tmp-common-core.jar").toFile()).readBytes()
        for (core in ModuleLoader.CORE_MODULES) {
            putArtifact("io.izzel.taboolib", core, "7.0.0", if (core == "common-core") commonCoreJar else emptyJarBytes)
        }
        val mockProviderJar = buildMockBukkitProviderJar(commonCoreDir, workDir.resolve("tmp-mock-provider"))
        putArtifact("io.izzel.taboolib", "platform-bukkit", "7.0.0", mockProviderJar)
        putArtifact("io.izzel.taboolib", "platform-bukkit-xseries", "7.0.0", emptyJarBytes)
    }

    /**
     * 编译最小真实 {@code PlatformProvider} + {@code PlatformSession} + {@code META-INF/services/taboolib.common.runtime.platform.PlatformProvider} JAR，
     * 经生产 {@code RuntimeLoader} 重定位至 {@code taboolib_6_4_kt18.*} 后由 {@code BukkitPlugin$Bridge} 通过 {@code ServiceLoader} 零反射发现。
     */
    private fun buildMockBukkitProviderJar(commonCoreClassesDir: File, workDir: Path): ByteArray {
        val srcDir = workDir.resolve("src")
        val outDir = workDir.resolve("classes")
        Files.createDirectories(srcDir.resolve("taboolib/platform"))
        Files.createDirectories(outDir)
        val javaFile = srcDir.resolve("taboolib/platform/MockBukkitProvider.java")
        Files.write(javaFile, """
            package taboolib.platform;
            import taboolib.common.LifeCycle;
            import taboolib.common.LifeCycleTask;
            import taboolib.common.TabooLib;
            import taboolib.common.runtime.ContextKey;
            import taboolib.common.runtime.platform.PlatformProvider;
            import taboolib.common.runtime.platform.PlatformSession;
            import taboolib.common.runtime.PluginContext;
            import java.io.File;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.CopyOnWriteArrayList;
            import java.util.function.Supplier;

            public class MockBukkitProvider implements PlatformProvider {
                public static final List<String> EVENTS = new CopyOnWriteArrayList<>();

                @Override
                public String platformId() { return "bukkit"; }

                @Override
                public PlatformSession open(PluginContext ctx) {
                    return new StubSession(ctx);
                }

                public static final class StubSession implements PlatformSession {
                    private final PluginContext ctx;
                    StubSession(PluginContext ctx) {
                        this.ctx = ctx;
                    }
                    @Override public PluginContext getContext() { return ctx; }
                    @Override public void lifeCycle(LifeCycle stage) {
                        EVENTS.add(stage.name().toLowerCase() + ":" + ctx.getPluginId());
                        if (stage == LifeCycle.DISABLE) {
                            close();
                        }
                    }
                    @Override public void scheduleActive() {
                    }
                    @Override public void close() {
                        ClassLoader pcl = ctx.getPluginClassLoader();
                        if (pcl != null) TabooLib.unregisterContext(pcl, ctx);
                        ctx.close();
                    }
                }
            }
        """.trimIndent().toByteArray(StandardCharsets.UTF_8))

        val compiler = ToolProvider.getSystemJavaCompiler() ?: error("JDK javac required")
        val rc = compiler.run(
            null, null, null,
            "-source", "8", "-target", "8",
            "-cp", commonCoreClassesDir.absolutePath,
            "-d", outDir.toAbsolutePath().toString(),
            javaFile.toAbsolutePath().toString()
        )
        assertEquals(0, rc, "MockBukkitProvider compilation must succeed")

        val baos = java.io.ByteArrayOutputStream()
        JarOutputStream(baos).use { jos ->
            Files.walk(outDir).filter { Files.isRegularFile(it) }.forEach { f ->
                val rel = outDir.relativize(f).toString().replace('\\', '/')
                jos.putNextEntry(JarEntry(rel))
                jos.write(Files.readAllBytes(f))
                jos.closeEntry()
            }
            jos.putNextEntry(JarEntry("META-INF/services/taboolib.common.runtime.platform.PlatformProvider"))
            jos.write("taboolib.platform.MockBukkitProvider\n".toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
        }
        return baos.toByteArray()
    }

    /**
     * 生成包含真实 manifest.properties、env.properties 与重定位后的真实 BukkitPlugin / BukkitPlugin$Bridge 的插件 JAR。
     */
    private fun buildSharedPluginJar(
        out: File,
        pluginId: String,
        pluginPkg: String,
        envProps: String,
    ): File {
        val simpleName = if (pluginId.startsWith("Alpha")) "AlphaTabooPlugin" else "BetaTabooPlugin"
        val shellInternal = pluginPkg.replace('.', '/') + "/boot/$simpleName"
        val remapper = object : Remapper() {
            override fun map(internalName: String): String {
                if (internalName == "taboolib/platform/BukkitPlugin") return shellInternal
                if (internalName.startsWith("taboolib/platform/BukkitPlugin$")) {
                    return shellInternal + internalName.substring("taboolib/platform/BukkitPlugin".length)
                }
                return internalName
            }
        }
        fun remapClass(srcClass: Class<*>): ByteArray {
            val res = srcClass.name.replace('.', '/') + ".class"
            val raw = srcClass.classLoader.getResourceAsStream(res)!!.use { it.readBytes() }
            val cw = ClassWriter(0)
            ClassReader(raw).accept(ClassRemapper(cw, remapper), 0)
            return cw.toByteArray()
        }

        JarOutputStream(FileOutputStream(out)).use { jos ->
            val manifest = """
                runtime-mode=shared
                series=7.0
                version=7.0.0
                kotlin=1.8.22
                kotlin-coroutines=null
                modules=common-core,platform-bukkit
                plugin-id=$pluginId
                plugin-package=$pluginPkg
            """.trimIndent() + "\n"
            jos.putNextEntry(JarEntry(PluginManifest.MANIFEST_PATH))
            jos.write(manifest.toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()

            jos.putNextEntry(JarEntry("META-INF/taboolib/env.properties"))
            jos.write(envProps.toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()

            // 真实重定位的 BukkitPlugin + BukkitPlugin$Bridge
            jos.putNextEntry(JarEntry("$shellInternal.class"))
            jos.write(remapClass(BukkitPlugin::class.java))
            jos.closeEntry()

            val bridgeClass = Class.forName("taboolib.platform.BukkitPlugin\$Bridge", false, BukkitPlugin::class.java.classLoader)
            jos.putNextEntry(JarEntry("$shellInternal\$Bridge.class"))
            jos.write(remapClass(bridgeClass))
            jos.closeEntry()
        }
        return out
    }
}

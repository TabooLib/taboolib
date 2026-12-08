package taboolib.module.nms

import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.SimpleServicesManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.tabooproject.reflex.Reflex
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.module.nms.remap.RemapHelper
import taboolib.module.nms.remap.RemapReflex
import taboolib.module.nms.remap.RemapReflexPaper
import taboolib.module.nms.remap.RemapReflexSpigot
import taboolib.module.nms.remap.RemapTranslation
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Logger

/**
 * 验证 RemapHelper（共享类型缓存 + 插件类上下文隔离 + 热重载 0 泄漏）与 RemapReflex（Spigot/Paper 重映射 + 单例注册防膨胀）。
 */
class RemapHelperAndReflexTest {

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setupMockServer() {
        val services = SimpleServicesManager()
        val pm = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PluginManager::class.java)) { _, m, _ ->
            when (m.name) {
                "getPlugins" -> emptyArray<org.bukkit.plugin.Plugin>()
                "getPlugin" -> null
                "isPluginEnabled" -> false
                else -> null
            }
        } as PluginManager
        val serverProxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Server::class.java)) { _, m, _ ->
            when (m.name) {
                "getPluginManager" -> pm
                "getServicesManager" -> services
                "getLogger" -> Logger.getLogger("RemapHelperAndReflexTest")
                "getName" -> "Paper"
                "getVersion" -> "git-Paper-133 (MC: 1.21.1)"
                "getBukkitVersion" -> "1.21.1-R0.1-SNAPSHOT"
                else -> null
            }
        } as Server
        val serverField = Bukkit::class.java.getDeclaredField("server")
        serverField.isAccessible = true
        serverField.set(null, MockPaperServer(serverProxy))
    }

    private class MockPaperServer(delegate: Server) : Server by delegate

    @AfterEach
    fun tearDown() {
        MinecraftVersion.overrideMappings(null, null)
    }

    @Test
    fun testRemapHelperParameterAndReturnTypeChecks() {
        assertTrue(RemapHelper.checkParameterType("(Ljava/lang/String;I)V", "(Ljava/lang/String;I)V"))
        assertTrue(RemapHelper.checkParameterType("(Ljava/lang/String;Ljava/lang/Integer;)V", "(Ljava/lang/CharSequence;I)V"))
        assertFalse(RemapHelper.checkParameterType("(Ljava/lang/String;)V", "(Ljava/util/UUID;)V"))

        assertTrue(RemapHelper.checkParameterType(arrayOf<Any?>("hello", 42), "(Ljava/lang/CharSequence;I)V"))
        assertFalse(RemapHelper.checkParameterType(arrayOf<Any?>("hello", "notInt"), "(Ljava/lang/String;I)V"))

        assertTrue(RemapHelper.checkReturnType("()Ljava/lang/String;", "(I)Ljava/lang/String;"))
        assertFalse(RemapHelper.checkReturnType("()Ljava/lang/String;", "()I"))
    }

    @Test
    fun testRemapHelperIsolatesPluginClassesPerContextAndReleasesOnUnload() {
        val desc = "(Lcom/test/remap/CustomArg;I)V"
        val jarV1 = buildSimpleClassJar(tempDir.resolve("remap-v1.jar").toFile(), "com/test/remap/CustomArg")
        val jarV2 = buildSimpleClassJar(tempDir.resolve("remap-v2.jar").toFile(), "com/test/remap/CustomArg")
        val dataV1 = tempDir.resolve("data-v1").toFile().apply { mkdirs() }
        val dataV2 = tempDir.resolve("data-v2").toFile().apply { mkdirs() }

        val globalCacheField = RemapHelper::class.java.getDeclaredField("descriptorTypeCacheMap")
        globalCacheField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val globalCache = globalCacheField.get(RemapHelper) as ConcurrentHashMap<String, Array<Class<*>>>

        val (clV1Ref, clsV1Identity) = loadAndUnloadV1(jarV1, dataV1, desc, globalCache)

        // 卸载 v1 后再加载同名类的 v2 插件，必须解析到新 ClassLoader 的 Class 而非命中旧类
        val clV2 = ChildFirstClassLoader(arrayOf(jarV2.toURI().toURL()), javaClass.classLoader)
        val ctxV2 = PluginContext("RemapPluginV2", "2.0.0", dataV2, jarV2, clV2, Any(), null)
        try {
            ScopedContext.runWith(ctxV2) {
                val typesV2 = RemapHelper.getParameterTypes(desc)
                assertSame(clV2, typesV2[0].classLoader)
                assertNotEquals(clsV1Identity, System.identityHashCode(typesV2[0]), "Reloaded plugin must resolve fresh Class<?>, not stale v1 class")
                val argV2 = typesV2[0].getDeclaredConstructor().newInstance()
                assertTrue(RemapHelper.checkParameterType(arrayOf<Any?>(argV2, 9), desc))
            }
            assertFalse(globalCache.containsKey(desc))
        } finally {
            ctxV2.close()
            clV2.close()
        }

        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline && clV1Ref.get() != null) {
            System.gc()
            Thread.sleep(50)
        }
        assertNull(clV1Ref.get(), "Unloaded plugin ClassLoader must be GC'd (not pinned by RemapHelper cache)")
    }

    private fun loadAndUnloadV1(
        jarV1: File,
        dataV1: File,
        desc: String,
        globalCache: ConcurrentHashMap<String, Array<Class<*>>>,
    ): Pair<WeakReference<ClassLoader>, Int> {
        val clV1 = ChildFirstClassLoader(arrayOf(jarV1.toURI().toURL()), javaClass.classLoader)
        val clV1Ref = WeakReference<ClassLoader>(clV1)
        val ctxV1 = PluginContext("RemapPluginV1", "1.0.0", dataV1, jarV1, clV1, Any(), null)
        val clsV1Identity: Int
        try {
            clsV1Identity = ScopedContext.callWith(ctxV1) {
                val typesV1 = RemapHelper.getParameterTypes(desc)
                assertEquals(2, typesV1.size)
                assertSame(clV1, typesV1[0].classLoader)
                assertEquals(Int::class.javaPrimitiveType, typesV1[1])
                val argInstance = typesV1[0].getDeclaredConstructor().newInstance()
                assertTrue(RemapHelper.checkParameterType(arrayOf<Any?>(argInstance, 7), desc))
                System.identityHashCode(typesV1[0])
            }
            // 关键不变量：含插件类的描述符绝不可写入全局静态缓存
            assertFalse(globalCache.containsKey(desc), "Plugin-owned descriptor must never be stored in global descriptorTypeCacheMap")
        } finally {
            ctxV1.close()
            clV1.close()
        }
        return clV1Ref to clsV1Identity
    }

    @Test
    fun testRemapReflexSpigotAndPaperFieldAndMethodResolution() {
        val spigotMap = Mapping().apply {
            fields += Mapping.Field("net.minecraft.test.SpigotEntity", "obfId", "spigotId")
            methods += Mapping.Method("net.minecraft.test.SpigotEntity", "obfTick", "spigotTick", "(I)V")
            methods += Mapping.Method("net.minecraft.test.SpigotEntity", "obfTickStr", "spigotTick", "(Ljava/lang/String;)V")
        }
        val paperMap = Mapping().apply {
            classMapSpigotToMojang["net.minecraft.test.SpigotEntity"] = "net.minecraft.test.MojangEntity"
            classMapMojangToSpigot["net.minecraft.test.MojangEntity"] = "net.minecraft.test.SpigotEntity"
            fields += Mapping.Field("net.minecraft.test.MojangEntity", "obfId", "mojangId")
            methods += Mapping.Method("net.minecraft.test.MojangEntity", "obfTick", "mojangTick", "(I)V")
            methods += Mapping.Method("net.minecraft.test.MojangEntity", "obfTickStr", "mojangTick", "(Ljava/lang/String;)V")
        }
        MinecraftVersion.overrideMappings(spigotMap, paperMap)

        val spigotRemapper = RemapReflexSpigot()
        spigotRemapper.fieldRemapCacheMap.clear()
        spigotRemapper.methodRemapCacheMap.clear()
        // Spigot 环境：Mojang 名与 Spigot 名均映射至 Mojang Obf 名，且区分参数重载
        assertEquals("obfId", spigotRemapper.field("net.minecraft.test.SpigotEntity", "mojangId"))
        assertEquals("obfId", spigotRemapper.field("net.minecraft.test.MojangEntity", "spigotId"))
        assertEquals("obfTick", spigotRemapper.method("net.minecraft.test.SpigotEntity", "mojangTick", 123))
        assertEquals("obfTickStr", spigotRemapper.method("net.minecraft.test.SpigotEntity", "spigotTick", "abc"))
        assertEquals("net.minecraft.test.MojangEntity", spigotRemapper.translate("net/minecraft/test/SpigotEntity"))

        val paperRemapper = RemapReflexPaper()
        paperRemapper.fieldRemapCacheMap.clear()
        paperRemapper.methodRemapCacheMap.clear()
        // Paper 1.20.5+ 环境：Spigot 名与 Obf 名均映射至 Mojang Deobf 名，且区分参数重载
        assertEquals("mojangId", paperRemapper.field("net.minecraft.test.SpigotEntity", "spigotId"))
        assertEquals("mojangId", paperRemapper.field("net.minecraft.test.MojangEntity", "obfId"))
        assertEquals("mojangTick", paperRemapper.method("net.minecraft.test.SpigotEntity", "spigotTick", 123))
        assertEquals("mojangTick", paperRemapper.method("net.minecraft.test.MojangEntity", "obfTickStr", "abc"))
    }

    @Test
    fun testMinecraftVersionInitRegistersRemapperOnlyOnceAcrossMultiplePluginInits() {
        val guardField = MinecraftVersion::class.java.getDeclaredField("reflexRemapperRegistered")
        guardField.isAccessible = true
        val guard = guardField.get(MinecraftVersion) as java.util.concurrent.atomic.AtomicBoolean
        val prevGuard = guard.get()
        val prevRemappers = Reflex.remapper.toList()
        try {
            Reflex.remapper.removeIf { it is RemapReflex }
            guard.set(false)

            val initMethod = MinecraftVersion::class.java.getDeclaredMethod("init")
            initMethod.isAccessible = true
            // 模拟 3 个插件依次触发 LifeCycle.LOAD + 热重载
            repeat(3) {
                initMethod.invoke(MinecraftVersion)
            }
            val registeredCount = Reflex.remapper.count { it is RemapReflex }
            assertEquals(1, registeredCount, "MinecraftVersion.init() must register at most 1 RemapReflex in shared kernel")
        } finally {
            guard.set(prevGuard)
            Reflex.remapper.clear()
            Reflex.remapper.addAll(prevRemappers)
        }
    }

    @Test
    fun testRemapTranslationDoesNotRewritePluginClassCollidingWithNmsSimpleName() {
        val paperMap = Mapping().apply {
            classMapSpigotToMojang["net.minecraft.network.protocol.PacketType"] = "java.lang.String"
            classMapMojangToSpigot["java.lang.String"] = "net.minecraft.network.protocol.PacketType"
        }
        MinecraftVersion.overrideMappings(Mapping(), paperMap)

        val translation = RemapTranslation()
        // 插件业务类与 NMS 类同名（如 PacketType）且在共享 CoreLayer 中不可见时，必须保持原类名不被改写。
        val pluginInternal = "sh/asgard/frontier/gameplay/story/cameron/api/protocol/PacketType"
        assertEquals(pluginInternal, translation.translateMojangToRuntimeOrKeep(pluginInternal))
        assertEquals(pluginInternal, translation.translateMojangToSpigotOrKeepRuntime(pluginInternal))
        // 同理，普通非 NMS 类也不应触发短类名回落
        val fakeString = "com/example/plugin/String"
        assertEquals(fakeString, translation.translateMojangToRuntimeOrKeep(fakeString))
    }

    private fun buildSimpleClassJar(jarFile: File, internalName: String): File {
        jarFile.parentFile?.mkdirs()
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
        mv.visitCode()
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(1, 1)
        mv.visitEnd()
        cw.visitEnd()
        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            jos.putNextEntry(JarEntry("$internalName.class"))
            jos.write(cw.toByteArray())
            jos.closeEntry()
        }
        return jarFile
    }

    private class ChildFirstClassLoader(urls: Array<URL>, parent: ClassLoader) : URLClassLoader(urls, parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name.startsWith("com.test.remap.")) {
                synchronized(getClassLoadingLock(name)) {
                    var c = findLoadedClass(name)
                    if (c == null) {
                        c = findClass(name)
                    }
                    if (resolve) resolveClass(c)
                    return c
                }
            }
            return super.loadClass(name, resolve)
        }
    }
}

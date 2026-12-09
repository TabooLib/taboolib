package taboolib.module.nms

import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.command.PluginCommand
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.ServicesManager
import org.bukkit.plugin.SimpleServicesManager
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.scheduler.BukkitScheduler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import taboolib.common.LifeCycle
import taboolib.common.light.LightPluginContainer
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.platform.BukkitRuntime
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.net.URL
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Logger
import javax.tools.ToolProvider

/**
 * 轻插件 NMS 真实执行、热重载 0 泄漏与 ProtocolHandler 根宿主锚定验收测试。
 */
class LightPluginNmsTest {

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun installMockBukkitServer() {
        val services = SimpleServicesManager()
        val pm = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PluginManager::class.java)) { _, m, _ ->
            when (m.name) {
                "getPlugins" -> emptyArray<org.bukkit.plugin.Plugin>()
                "getPlugin" -> null
                "isPluginEnabled" -> false
                else -> null
            }
        } as PluginManager
        val scheduler = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(BukkitScheduler::class.java)) { _, m, args ->
            if (m.name == "runTask" && args != null) {
                (args.firstOrNull { it is Runnable } as? Runnable)?.run()
            }
            null
        } as BukkitScheduler
        val serverProxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Server::class.java)) { _, m, _ ->
            when (m.name) {
                "getPluginManager" -> pm
                "getServicesManager" -> services
                "getScheduler" -> scheduler
                "getLogger" -> Logger.getLogger("LightPluginNmsTest")
                "getName" -> "Paper"
                "getVersion" -> "git-Paper-133 (MC: 1.21.1)"
                "getBukkitVersion" -> "1.21.1-R0.1-SNAPSHOT"
                "getPluginCommand" -> null
                else -> null
            }
        } as Server
        val server = MockPaperServer(serverProxy)
        val serverField = Bukkit::class.java.getDeclaredField("server")
        serverField.isAccessible = true
        serverField.set(null, server)

        // 注入离线 Spigot <-> Paper 映射，使单测在无真实 Paper JAR 环境下完整驱动 RemapTranslationTabooLib 真实字节码转译
        val spigotMap = Mapping().apply {
            methods += Mapping.Method("net.minecraft.test.SpigotFake", "a", "spigotRead", "()Ljava/lang/String;")
        }
        val paperMap = Mapping().apply {
            classMapSpigotToMojang["net.minecraft.test.SpigotFake"] = "taboolib.module.nms.LightPluginNmsTest\$MojangRuntimeTarget"
            classMapMojangToSpigot["taboolib.module.nms.LightPluginNmsTest\$MojangRuntimeTarget"] = "net.minecraft.test.SpigotFake"
            methods += Mapping.Method("taboolib.module.nms.LightPluginNmsTest\$MojangRuntimeTarget", "a", "mojangRead", "()Ljava/lang/String;")
        }
        MinecraftVersion.overrideMappings(spigotMap, paperMap)
    }

    @AfterEach
    fun clearMappingOverrides() {
        MinecraftVersion.overrideMappings(null, null)
    }

    object MojangRuntimeTarget {
        @JvmStatic
        fun mojangRead(): String = "REMAPPED-OK"
    }

    private class MockPaperServer(delegate: Server) : Server by delegate

    @Test
    fun testLightPluginNmsProxyRealExecutionHotReloadV1ToV2AndZeroLeakGc() {
        val prevOverride = System.getProperty("taboolib.light-plugins")
        System.setProperty("taboolib.light-plugins", tempDir.resolve("unused-native").toFile().absolutePath)
        events.clear()
        try {
            val refs = runNmsProxyReloadCycle()
            val deadline = System.currentTimeMillis() + 6_000L
            while (System.currentTimeMillis() < deadline && refs.any { it.get() != null }) {
                System.gc()
                Thread.sleep(50)
            }
            assertEquals(
                0,
                refs.count { it.get() != null },
                "All LightPluginClassLoader and AsmClassLoader.Scoped instances must be GC'd after reload/unload"
            )
        } finally {
            if (prevOverride == null) System.clearProperty("taboolib.light-plugins")
            else System.setProperty("taboolib.light-plugins", prevOverride)
        }
    }

    private fun runNmsProxyReloadCycle(): List<WeakReference<ClassLoader>> {
        val hostJar = buildEmptyMarkerJar(tempDir.resolve("NmsHost.jar").toFile(), "com/test/nmshost/Anchor")
        val hostData = tempDir.resolve("host-data").toFile().apply { mkdirs() }
        val lightDir = tempDir.resolve("light-dir").toFile().apply { mkdirs() }
        val proxyJar = File(lightDir, "nms-feature.jar")

        // 先编译 v1：包含抽象接口 + Impl 实现类 + 内部辅助类，由 LightPlugin 经 nmsProxy<T>() 动态 ASM 转译并实际调用
        compileLightNmsProxyJar(tempDir.resolve("v1").toFile(), proxyJar, "V1", "1.0.0")

        val hostCl = ChildFirstCL(arrayOf(hostJar.toURI().toURL()), javaClass.classLoader)
        val hostSession = BukkitRuntime.createAndAttach(
            createMockPlugin("NmsHost", hostData),
            "NmsHost",
            "1.0.0",
            hostData,
            hostJar,
            hostCl,
            "com.test.nmshost",
        )
        val refs = ArrayList<WeakReference<ClassLoader>>()
        try {
            hostSession.lifeCycle(LifeCycle.CONST); hostSession.lifeCycle(LifeCycle.INIT); hostSession.lifeCycle(LifeCycle.LOAD); hostSession.lifeCycle(LifeCycle.ENABLE)
            val container = LightPluginContainer.of(hostSession.context, lightDir)

            val r1 = container.load(proxyJar)
            assertTrue(r1.success, "v1 load failed: ${r1.message} ${r1.cause?.stackTraceToString()}")
            val lp1 = r1.plugin!!
            refs += WeakReference<ClassLoader>(lp1.classLoader)
            refs += WeakReference<ClassLoader>(AsmClassLoader.forContext(lp1.context))

            // 验证 v1 真正通过 AsmClassLoader.Scoped + RemapTranslationTabooLib 完成类名与方法名转译并执行
            assertTrue(
                events.any { it == "NMS_PROXY:V1:inner=INNER-V1:remapped=REMAPPED-OK:scoped=true" },
                "Expected real v1 nmsProxy execution, got events=$events"
            )

            assertTrue("ANNOTATED:V1:REMAPPED-OK:true" in events, events.toString())

            // Windows 原地覆盖 JAR 为 v2（同名类 com.test.lightnms.DemoNmsImpl，改返回值）并原地热重载
            events.clear()
            compileLightNmsProxyJar(tempDir.resolve("v2").toFile(), proxyJar, "V2", "2.0.0")
            val r2 = container.reload("nms-feature")
            assertTrue(r2.success, "v2 reload failed: ${r2.message} ${r2.cause?.stackTraceToString()}")
            val lp2 = r2.plugin!!
            assertNotSame(lp1.classLoader, lp2.classLoader)
            refs += WeakReference<ClassLoader>(lp2.classLoader)
            refs += WeakReference<ClassLoader>(AsmClassLoader.forContext(lp2.context))

            // 关键证明：没有 LinkageError、没有命中旧 v1 实例缓存，确实执行了新 v2 的转译字节码
            assertTrue(
                events.any { it == "NMS_PROXY:V2:inner=INNER-V2:remapped=REMAPPED-OK:scoped=true" },
                "Expected real v2 nmsProxy execution after hot reload, got events=$events"
            )

            assertTrue("ANNOTATED:V2:REMAPPED-OK:true" in events, events.toString())
            assertTrue(container.unload("nms-feature").success)
        } finally {
            hostSession.lifeCycle(LifeCycle.DISABLE)
            hostCl.close()
        }
        return refs
    }

    @Test
    fun testProtocolHandlerAnchorsOnRootHostEvenWhenStartedFromLightPlugin() {
        val hostJar = buildEmptyMarkerJar(tempDir.resolve("ProtoHost.jar").toFile(), "com/test/protohost/Anchor")
        val childJar = buildEmptyMarkerJar(tempDir.resolve("ProtoChild.jar").toFile(), "com/test/protochild/Anchor")
        val hostData = tempDir.resolve("proto-host-data").toFile().apply { mkdirs() }
        val childData = tempDir.resolve("proto-child-data").toFile().apply { mkdirs() }

        val hostCl = ChildFirstCL(arrayOf(hostJar.toURI().toURL()), javaClass.classLoader)
        val childCl = ChildFirstCL(arrayOf(childJar.toURI().toURL()), hostCl)
        val mockHostPlugin = createMockPlugin("ProtoHost", hostData)
        val hostCtx = PluginContext("ProtoHost", "1.0.0", hostData, hostJar, hostCl, mockHostPlugin, null)
        val childCtx = PluginContext("ProtoChild", "1.0.0", childData, childJar, childCl, mockHostPlugin, hostCtx)

        val resolveRoot = ProtocolHandler::class.java.getDeclaredMethod("resolveRootContext", PluginContext::class.java)
        resolveRoot.isAccessible = true
        assertSame(hostCtx, resolveRoot.invoke(ProtocolHandler, childCtx), "Child LightPlugin must anchor ProtocolHandler on root host")
        assertSame(hostCtx, resolveRoot.invoke(ProtocolHandler, hostCtx))

        // 验证即使卸载 childCtx，也不会动到属于 root host 的 hostPluginId/instance
        val hostIdField = ProtocolHandler::class.java.getDeclaredField("hostPluginId")
        hostIdField.isAccessible = true
        val prevHostId = hostIdField.get(ProtocolHandler)
        try {
            hostIdField.set(ProtocolHandler, "ProtoHost")
            val onDisable = ProtocolHandler::class.java.getDeclaredMethod("onDisable")
            onDisable.isAccessible = true
            ScopedContext.runWith(childCtx) {
                onDisable.invoke(ProtocolHandler)
            }
            assertEquals("ProtoHost", hostIdField.get(ProtocolHandler), "Unloading LightPlugin must never clear root host's ProtocolHandler")
        } finally {
            hostIdField.set(ProtocolHandler, prevHostId)
            childCtx.close()
            hostCtx.close()
            childCl.close()
            hostCl.close()
        }
    }

    private fun compileLightNmsProxyJar(workDir: File, outJar: File, tag: String, version: String) {
        workDir.mkdirs()
        // 编译期 Spigot 假类桩（绝不打进轻插件 JAR，唯有 RemapTranslationTabooLib 真实转译到 MojangRuntimeTarget.mojangRead() 才能运行）
        val stubSrcDir = File(workDir, "stub-src").apply { mkdirs() }
        val stubClsDir = File(workDir, "stub-cls").apply { mkdirs() }
        val stubFile = File(stubSrcDir, "net/minecraft/test/SpigotFake.java").apply {
            parentFile.mkdirs()
            writeText("package net.minecraft.test; public class SpigotFake { public static String spigotRead() { return \"UNREMAPPED\"; } }", StandardCharsets.UTF_8)
        }
        val compiler = ToolProvider.getSystemJavaCompiler() ?: error("JDK compiler required")
        assertEquals(0, compiler.run(null, null, null, "-encoding", "UTF-8", "-d", stubClsDir.absolutePath, stubFile.absolutePath))

        val sources = linkedMapOf(
            "com/test/lightnms/DemoNms.java" to """
                package com.test.lightnms;
                public abstract class DemoNms {
                    public abstract String evaluate();
                }
            """.trimIndent(),
            "com/test/lightnms/DemoNmsImpl.java" to """
                package com.test.lightnms;
                import net.minecraft.test.SpigotFake;
                public class DemoNmsImpl extends DemoNms {
                    private static final class InnerHelper {
                        static String badge() { return "INNER-$tag"; }
                    }
                    @Override
                    public String evaluate() {
                        boolean scoped = getClass().getClassLoader().getClass().getName().contains("AsmClassLoader${'$'}Scoped");
                        return "NMS_PROXY:$tag:inner=" + InnerHelper.badge() + ":remapped=" + SpigotFake.spigotRead() + ":scoped=" + scoped;
                    }
                }
            """.trimIndent(),
            "com/test/lightnms/Annotated.java" to """
                package com.test.lightnms;
                @taboolib.module.nms.NMSProxy public class Annotated {
                    static class Inner { String read() { return net.minecraft.test.SpigotFake.spigotRead(); } }
                    String evaluate() { return "ANNOTATED:$tag:" + new Inner().read() + ":" + (getClass().getClassLoader() == DemoNmsEntry.class.getClassLoader()); }
                }
            """.trimIndent(),
            "com/test/lightnms/DemoNmsEntry.java" to """
                package com.test.lightnms;
                import taboolib.common.LifeCycle;
                import taboolib.common.platform.Awake;
                import taboolib.module.nms.LightPluginNmsTest;
                import taboolib.module.nms.MinecraftServerUtilKt;
                public final class DemoNmsEntry {
                    @Awake(LifeCycle.ENABLE)
                    public static void onEnable() {
                        DemoNms proxy = MinecraftServerUtilKt.nmsProxy(DemoNms.class, "{name}Impl", new Object[0]);
                        LightPluginNmsTest.getEvents().add(proxy.evaluate());
                        LightPluginNmsTest.getEvents().add(new Annotated().evaluate());
                    }
                }
            """.trimIndent(),
        )
        val srcDir = File(workDir, "src").apply { mkdirs() }
        val clsDir = File(workDir, "classes").apply { mkdirs() }
        val javaFiles = sources.map { (rel, content) ->
            File(srcDir, rel).apply {
                parentFile.mkdirs()
                writeText(content, StandardCharsets.UTF_8)
            }
        }
        val cp = stubClsDir.absolutePath + File.pathSeparator + System.getProperty("java.class.path")
        val rc = compiler.run(
            null,
            null,
            null,
            "-encoding", "UTF-8",
            "-cp", cp,
            "-d", clsDir.absolutePath,
            *javaFiles.map { it.absolutePath }.toTypedArray()
        )
        assertEquals(0, rc, "javac failed for $outJar")
        outJar.parentFile?.mkdirs()
        JarOutputStream(FileOutputStream(outJar)).use { jos ->
            clsDir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(clsDir).invariantSeparatorsPath
                val entry = if (rel == "com/test/lightnms/Annotated.class" || rel == "com/test/lightnms/Annotated\$Inner.class") {
                    "META-INF/taboolib/nms-proxy/${rel.removeSuffix(".class")}.bin"
                } else rel
                jos.putNextEntry(JarEntry(entry))
                jos.write(f.readBytes())
                jos.closeEntry()
            }
            jos.putNextEntry(JarEntry("META-INF/taboolib/nms-proxy/index"))
            jos.write("com.test.lightnms.Annotated\ncom.test.lightnms.Annotated\$Inner\n".toByteArray())
            jos.closeEntry()
            val yml = "name: nms-feature\nversion: $version\nmain: com.test.lightnms.boot.BukkitPlugin\n"
            jos.putNextEntry(JarEntry("plugin.yml"))
            jos.write(yml.toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(outJar, "META-INF/taboolib/index")
    }

    private fun buildEmptyMarkerJar(jarFile: File, internalName: String): File {
        jarFile.parentFile?.mkdirs()
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        cw.visitEnd()
        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            jos.putNextEntry(JarEntry("$internalName.class"))
            jos.write(cw.toByteArray())
            jos.closeEntry()
        }
        org.tabooproject.reflex.index.ClassIndexWriter.appendToJar(jarFile, "META-INF/taboolib/index")
        return jarFile
    }

    private fun createMockPlugin(name: String, dataFolder: File): org.bukkit.plugin.Plugin {
        val desc = PluginDescriptionFile(name, "1.0.0", "com.test.$name.Main")
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(org.bukkit.plugin.Plugin::class.java)) { _, m, _ ->
            when (m.name) {
                "getName" -> name
                "getDescription" -> desc
                "getDataFolder" -> dataFolder
                "getLogger" -> Logger.getLogger(name)
                "isEnabled" -> true
                "getServer" -> Bukkit.getServer()
                "toString" -> "MockPlugin($name)"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                else -> null
            }
        } as org.bukkit.plugin.Plugin
    }

    private class ChildFirstCL(urls: Array<URL>, parent: ClassLoader) : URLClassLoader(urls, parent)

    companion object {
        @JvmStatic
        val events = CopyOnWriteArrayList<String>()
    }
}

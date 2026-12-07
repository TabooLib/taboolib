package taboolib.module.nms

import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.SimpleServicesManager
import org.bukkit.scheduler.BukkitScheduler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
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
import javax.tools.ToolProvider

/**
 * 6.5 共享核多插件 NMS 隔离验收单测：
 * 验证同服两个插件定义同名同包 `com.test.shared.SharedProxy` / `SharedProxyImpl` 时：
 * 1. 各自通过独立的 AsmClassLoader.Scoped 与 PluginContext 缓存加载与转译，互不碰撞、不报 LinkageError；
 * 2. 卸载插件 A 后，插件 B 的 nmsProxy 持续正常工作，且插件 A 的 PluginClassLoader 与 AsmClassLoader.Scoped 被彻底 GC。
 */
class NmsMultiPluginIsolationTest {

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
                "getLogger" -> Logger.getLogger("NmsMultiPluginIsolationTest")
                "getName" -> "Paper"
                "getVersion" -> "git-Paper-133 (MC: 1.21.1)"
                "getBukkitVersion" -> "1.21.1-R0.1-SNAPSHOT"
                else -> null
            }
        } as Server
        val serverField = Bukkit::class.java.getDeclaredField("server")
        serverField.isAccessible = true
        serverField.set(null, MockPaperServer(serverProxy))

        val spigotMap = Mapping().apply {
            methods += Mapping.Method("net.minecraft.test.MultiSpigotStub", "a", "readVal", "()Ljava/lang/String;")
        }
        val paperMap = Mapping().apply {
            classMapSpigotToMojang["net.minecraft.test.MultiSpigotStub"] = "taboolib.module.nms.NmsMultiPluginIsolationTest\$RuntimeTarget"
            classMapMojangToSpigot["taboolib.module.nms.NmsMultiPluginIsolationTest\$RuntimeTarget"] = "net.minecraft.test.MultiSpigotStub"
            methods += Mapping.Method("taboolib.module.nms.NmsMultiPluginIsolationTest\$RuntimeTarget", "a", "targetVal", "()Ljava/lang/String;")
        }
        MinecraftVersion.overrideMappings(spigotMap, paperMap)
    }

    @AfterEach
    fun tearDown() {
        MinecraftVersion.overrideMappings(null, null)
    }

    object RuntimeTarget {
        @JvmStatic
        fun targetVal(): String = "SHARED-REMAPPED"
    }

    private class MockPaperServer(delegate: Server) : Server by delegate

    @Test
    fun testTwoPluginsWithSameNamedNmsProxyAreIsolatedAndUnloadWithoutLeak() {
        val jarA = tempDir.resolve("plugin-a.jar").toFile()
        val jarB = tempDir.resolve("plugin-b.jar").toFile()
        compileSharedProxyJar(tempDir.resolve("src-a").toFile(), jarA, "PLUGIN-A")
        compileSharedProxyJar(tempDir.resolve("src-b").toFile(), jarB, "PLUGIN-B")

        val dataHost = tempDir.resolve("data-host").toFile().apply { mkdirs() }
        val dataA = tempDir.resolve("data-a").toFile().apply { mkdirs() }
        val dataB = tempDir.resolve("data-b").toFile().apply { mkdirs() }
        val hostJar = tempDir.resolve("host.jar").toFile().apply { writeBytes(ByteArray(0)) }
        val hostCtx = PluginContext("MultiHost", "1.0.0", dataHost, hostJar, javaClass.classLoader, createMockPlugin("MultiHost", dataHost), null)

        val clB = ChildFirstCL(arrayOf(jarB.toURI().toURL()), javaClass.classLoader)
        val ctxB = PluginContext("PluginB", "1.0.0", dataB, jarB, clB, createMockPlugin("PluginB", dataB), hostCtx)

        try {
            // 1. 先加载插件 A 与插件 B，两者同名同包 `com.test.shared.SharedProxy`，经独立 AsmClassLoader.Scoped 转译
            val refsA = runPluginAAndUnload(jarA, dataA, hostCtx, ctxB, clB)

            // 2. 插件 A 卸载并关闭后，插件 B 的同名 nmsProxy 必须不受影响
            val resultBAfterAUnload = ScopedContext.callWith(ctxB) {
                val entryB = clB.loadClass("com.test.shared.SharedProxyCaller")
                entryB.getMethod("call").invoke(null) as String
            }
            assertEquals("PLUGIN-B:SHARED-REMAPPED", resultBAfterAUnload)

            // 3. 插件 A 的 ClassLoader 和 AsmClassLoader.Scoped 必须全部可被 GC 回收
            val deadline = System.currentTimeMillis() + 6_000L
            while (System.currentTimeMillis() < deadline && refsA.any { it.get() != null }) {
                System.gc()
                Thread.sleep(50)
            }
            val alive = refsA.mapNotNull { it.get()?.javaClass?.name }
            assertEquals(
                emptyList<String>(),
                alive,
                "PluginA ClassLoader and its AsmClassLoader.Scoped must be GC'd after PluginA unloads",
            )
        } finally {
            ctxB.close()
            clB.close()
            hostCtx.close()
        }
    }

    private fun runPluginAAndUnload(
        jarA: File,
        dataA: File,
        hostCtx: PluginContext,
        ctxB: PluginContext,
        clB: ClassLoader,
    ): List<WeakReference<ClassLoader>> {
        val clA = ChildFirstCL(arrayOf(jarA.toURI().toURL()), javaClass.classLoader)
        val ctxA = PluginContext("PluginA", "1.0.0", dataA, jarA, clA, createMockPlugin("PluginA", dataA), hostCtx)
        val refsA = ArrayList<WeakReference<ClassLoader>>()
        try {
            val resultA = ScopedContext.callWith(ctxA) {
                val entryA = clA.loadClass("com.test.shared.SharedProxyCaller")
                entryA.getMethod("call").invoke(null) as String
            }
            val resultB = ScopedContext.callWith(ctxB) {
                val entryB = clB.loadClass("com.test.shared.SharedProxyCaller")
                entryB.getMethod("call").invoke(null) as String
            }
            assertEquals("PLUGIN-A:SHARED-REMAPPED", resultA)
            assertEquals("PLUGIN-B:SHARED-REMAPPED", resultB)
            assertNotSame(AsmClassLoader.forContext(ctxA), AsmClassLoader.forContext(ctxB))

            refsA += WeakReference<ClassLoader>(clA)
            refsA += WeakReference<ClassLoader>(AsmClassLoader.forContext(ctxA))
        } finally {
            ctxA.close()
            org.tabooproject.reflex.Reflex.evict(clA)
            clA.close()
        }
        return refsA
    }

    private fun compileSharedProxyJar(workDir: File, outJar: File, badge: String) {
        workDir.mkdirs()
        val stubSrcDir = File(workDir, "stub-src").apply { mkdirs() }
        val stubClsDir = File(workDir, "stub-cls").apply { mkdirs() }
        val stubFile = File(stubSrcDir, "net/minecraft/test/MultiSpigotStub.java").apply {
            parentFile.mkdirs()
            writeText("package net.minecraft.test; public class MultiSpigotStub { public static String readVal() { return \"RAW\"; } }", StandardCharsets.UTF_8)
        }
        val compiler = ToolProvider.getSystemJavaCompiler() ?: error("JDK compiler required")
        assertEquals(0, compiler.run(null, null, null, "-encoding", "UTF-8", "-d", stubClsDir.absolutePath, stubFile.absolutePath))

        val sources = linkedMapOf(
            "com/test/shared/SharedProxy.java" to """
                package com.test.shared;
                public abstract class SharedProxy {
                    public abstract String eval();
                }
            """.trimIndent(),
            "com/test/shared/SharedProxyImpl.java" to """
                package com.test.shared;
                import net.minecraft.test.MultiSpigotStub;
                public class SharedProxyImpl extends SharedProxy {
                    @Override
                    public String eval() {
                        return "$badge:" + MultiSpigotStub.readVal();
                    }
                }
            """.trimIndent(),
            "com/test/shared/SharedProxyCaller.java" to """
                package com.test.shared;
                import taboolib.module.nms.MinecraftServerUtilKt;
                public final class SharedProxyCaller {
                    public static String call() {
                        SharedProxy proxy = MinecraftServerUtilKt.nmsProxy(SharedProxy.class, "{name}Impl", new Object[0]);
                        return proxy.eval();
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
        assertEquals(0, compiler.run(null, null, null, "-encoding", "UTF-8", "-cp", cp, "-d", clsDir.absolutePath, *javaFiles.map { it.absolutePath }.toTypedArray()))

        outJar.parentFile?.mkdirs()
        JarOutputStream(FileOutputStream(outJar)).use { jos ->
            clsDir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(clsDir).invariantSeparatorsPath
                jos.putNextEntry(JarEntry(rel))
                jos.write(f.readBytes())
                jos.closeEntry()
            }
        }
    }

    @Test
    fun `static AsmClassLoader createNewClass and loadClass route plugin classes to Scoped loader`(@TempDir tempDir: Path) {
        val dir = tempDir.resolve("scoped-route").toFile().apply { mkdirs() }
        val loader = ChildFirstCL(arrayOf(dir.toURI().toURL()), javaClass.classLoader)
        val ctx = PluginContext(createMockPlugin("PluginDynamic", dir), "PluginDynamic", loader)
        try {
            val dynamicName = "dynamic.test.GeneratedProxy_${System.nanoTime()}"
            val internalName = dynamicName.replace('.', '/')
            val cw = org.objectweb.asm.ClassWriter(0)
            cw.visit(org.objectweb.asm.Opcodes.V1_8, org.objectweb.asm.Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
            cw.visitEnd()
            val bytes = cw.toByteArray()

            val defined = taboolib.common.runtime.ScopedContext.callWith(ctx) {
                AsmClassLoader.createNewClass(dynamicName, bytes)
            }
            assertSame(AsmClassLoader.forContext(ctx), defined.classLoader, "Plugin dynamic class must be defined in plugin Scoped loader")
            val loaded = taboolib.common.runtime.ScopedContext.callWith(ctx) {
                AsmClassLoader.loadClass(dynamicName)
            }
            assertSame(defined, loaded, "AsmClassLoader.loadClass must resolve class from plugin Scoped loader")
        } finally {
            ctx.close()
            loader.close()
        }
    }

    @Test
    fun `AsmClassLoader routes by constant pool owners across edge cases`(@TempDir tempDir: Path) {
        val dirA = tempDir.resolve("owner-a").toFile().apply { mkdirs() }
        val dirB = tempDir.resolve("caller-b").toFile().apply { mkdirs() }
        val nonce = System.nanoTime()

        fun writeClass(dir: File, internalName: String, access: Int = org.objectweb.asm.Opcodes.ACC_PUBLIC) {
            val file = File(dir, "$internalName.class").apply { parentFile.mkdirs() }
            val cw = org.objectweb.asm.ClassWriter(0)
            cw.visit(org.objectweb.asm.Opcodes.V1_8, access, internalName, null, "java/lang/Object", null)
            cw.visitEnd()
            file.writeBytes(cw.toByteArray())
        }

        val baseA = "com/test/owner/BaseEntity_$nonce"
        val apiItfA = "com/test/owner/ApiContract_$nonce"
        val javaxPluginClsA = "javax/custom/PluginEntity_$nonce"
        val helperB = "com/test/caller/CallerHelper_$nonce"
        val sharedShaded = "com/test/shaded/CommonBase_$nonce"

        writeClass(dirA, baseA)
        writeClass(dirA, apiItfA, org.objectweb.asm.Opcodes.ACC_PUBLIC or org.objectweb.asm.Opcodes.ACC_INTERFACE or org.objectweb.asm.Opcodes.ACC_ABSTRACT)
        writeClass(dirA, javaxPluginClsA)
        writeClass(dirA, sharedShaded)
        writeClass(dirB, helperB)
        writeClass(dirB, sharedShaded)

        val loaderA = URLClassLoader(arrayOf(dirA.toURI().toURL()), javaClass.classLoader)
        // loaderB 模拟依赖 PluginOwnerA（可解析 A 的公开接口，同时自有 helperB 与同名 sharedShaded）
        val loaderB = URLClassLoader(arrayOf(dirB.toURI().toURL()), loaderA)
        val ctxA = PluginContext(createMockPlugin("PluginOwnerA", dirA), "PluginOwnerA", loaderA)
        val ctxB = PluginContext(createMockPlugin("PluginCallerB", dirB), "PluginCallerB", loaderB)
        try {
            fun makeClassBytes(internalName: String, superName: String = "java/lang/Object", interfaces: Array<String>? = null, bodyRef: String? = null): ByteArray {
                val cw = org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS)
                cw.visit(org.objectweb.asm.Opcodes.V1_8, org.objectweb.asm.Opcodes.ACC_PUBLIC, internalName, null, superName, interfaces)
                if (bodyRef != null) {
                    val mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC or org.objectweb.asm.Opcodes.ACC_STATIC, "ref", "()Ljava/lang/Class;", null, null)
                    mv.visitCode()
                    mv.visitLdcInsn(org.objectweb.asm.Type.getObjectType(bodyRef))
                    mv.visitInsn(org.objectweb.asm.Opcodes.ARETURN)
                    mv.visitMaxs(1, 0)
                    mv.visitEnd()
                }
                cw.visitEnd()
                return cw.toByteArray()
            }

            // 1. 无 ScopedContext（第三方非 TabooLib 插件调用）按父类归属路由至 PluginOwnerA
            val proxy1Name = "dynamic.test.OwnerProxy1_$nonce"
            val proxy1 = AsmClassLoader.createNewClass(proxy1Name, makeClassBytes(proxy1Name.replace('.', '/'), superName = baseA))
            assertSame(AsmClassLoader.forContext(ctxA), proxy1.classLoader)
            assertSame(proxy1, AsmClassLoader.loadClass(proxy1Name))

            // 2. 跨插件工厂调用（线程绑定 PluginCallerB，但字节码仅引用 PluginOwnerA 类）路由至 PluginOwnerA
            val proxy2Name = "dynamic.test.OwnerProxy2_$nonce"
            val proxy2 = taboolib.common.runtime.ScopedContext.callWith(ctxB) {
                AsmClassLoader.createNewClass(proxy2Name, makeClassBytes(proxy2Name.replace('.', '/'), superName = baseA))
            }
            assertSame(AsmClassLoader.forContext(ctxA), proxy2.classLoader)

            // 3. 插件自有 javax/* 类不被硬编码前缀误杀（无 ScopedContext 仍归属 PluginOwnerA）
            val proxy3Name = "dynamic.test.JavaxSubProxy_$nonce"
            val proxy3 = AsmClassLoader.createNewClass(proxy3Name, makeClassBytes(proxy3Name.replace('.', '/'), superName = javaxPluginClsA))
            assertSame(AsmClassLoader.forContext(ctxA), proxy3.classLoader)

            // 4. 继承 java/lang/Object 且无接口、仅方法体引用 PluginOwnerA 类（无 ScopedContext 仍路由至 PluginOwnerA）
            val proxy4Name = "dynamic.test.BodyRefProxy_$nonce"
            val proxy4 = AsmClassLoader.createNewClass(proxy4Name, makeClassBytes(proxy4Name.replace('.', '/'), bodyRef = baseA))
            assertSame(AsmClassLoader.forContext(ctxA), proxy4.classLoader)

            // 5. PluginCallerB 实现 PluginOwnerA 接口且方法体引用 PluginCallerB 私有类：必须路由至 PluginCallerB（不误挂到 A）
            val proxy5Name = "dynamic.test.CrossImplProxy_$nonce"
            val proxy5 = taboolib.common.runtime.ScopedContext.callWith(ctxB) {
                AsmClassLoader.createNewClass(proxy5Name, makeClassBytes(proxy5Name.replace('.', '/'), interfaces = arrayOf(apiItfA), bodyRef = helperB))
            }
            assertSame(AsmClassLoader.forContext(ctxB), proxy5.classLoader)

            // 6. 两个插件都 shade 了同名 sharedShaded：不随机猜测，确定性回退到当前 ScopedContext (PluginCallerB)
            val proxy6Name = "dynamic.test.ShadedSubProxy_$nonce"
            val proxy6 = taboolib.common.runtime.ScopedContext.callWith(ctxB) {
                AsmClassLoader.createNewClass(proxy6Name, makeClassBytes(proxy6Name.replace('.', '/'), superName = sharedShaded))
            }
            assertSame(AsmClassLoader.forContext(ctxB), proxy6.classLoader)
            assertThrows(IllegalStateException::class.java) {
                AsmClassLoader.createNewClass(proxy6Name, makeClassBytes(proxy6Name.replace('.', '/'), superName = sharedShaded))
            }

            val sameName = "dynamic.test.Same_$nonce"
            val sameBytes = makeClassBytes(sameName.replace('.', '/'))
            val classA = AsmClassLoader.forContext(ctxA).createNewClass(sameName, sameBytes)
            val classB = AsmClassLoader.forContext(ctxB).createNewClass(sameName, sameBytes)
            assertNotSame(classA, classB)
            assertThrows(ClassNotFoundException::class.java) { AsmClassLoader.loadClass(sameName) }
            assertSame(classB, ScopedContext.callWith(ctxB) { AsmClassLoader.loadClass(sameName) })

            val signatureName = "dynamic.test.Signature_$nonce"
            val writer = org.objectweb.asm.ClassWriter(0)
            writer.visit(52, 0x0601, signatureName.replace('.', '/'), null, "java/lang/Object", null)
            writer.visitMethod(0x0401, "accept", "([L$baseA;)V", null, null).visitEnd()
            writer.visitEnd()
            val signature = AsmClassLoader.createNewClass(signatureName, writer.toByteArray())
            assertSame(loaderA.loadClass(baseA.replace('/', '.')), signature.declaredMethods.single().parameterTypes.single().componentType)
        } finally {
            ctxB.close()
            ctxA.close()
            loaderB.close()
            loaderA.close()
        }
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

    private class ChildFirstCL(urls: Array<URL>, parent: ClassLoader) : URLClassLoader(urls, parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name.startsWith("com.test.shared.")) {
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

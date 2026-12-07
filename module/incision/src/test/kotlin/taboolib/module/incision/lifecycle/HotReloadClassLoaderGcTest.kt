package taboolib.module.incision.lifecycle

import io.izzel.incision.bridge.IncisionBridge
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.module.incision.annotation.SurgeryDesk
import taboolib.module.incision.api.IncisionAccessor
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.api.VersionMatcher
import taboolib.module.incision.api.VersionMatchers
import taboolib.module.incision.dsl.SutureImpl
import taboolib.module.incision.gate.AdviceProxy
import taboolib.module.incision.gate.DefaultIncisionGate
import taboolib.module.incision.pred.AdviceCtx
import taboolib.module.incision.pred.PredCompiler
import taboolib.module.incision.pred.PredOps
import taboolib.module.incision.runtime.AdviceEntry
import taboolib.module.incision.runtime.AdviceKind
import taboolib.module.incision.runtime.CanonicalBridge
import taboolib.module.incision.runtime.SurgeryRegistry
import taboolib.module.incision.runtime.TheatreDispatcher
import taboolib.module.incision.weaver.BodiesClassGenerator
import taboolib.module.incision.weaver.BridgeClassLoader
import java.lang.ref.WeakReference
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

@DisplayName("独立 URLClassLoader 热重载与旧 ClassLoader GC 零泄漏")
class HotReloadClassLoaderGcTest {

    companion object {
        private const val DYN_PKG = "taboolib.module.incision.testdyn"
        private const val TARGET_BINARY = "$DYN_PKG.HotTarget"
        private const val TARGET_INTERNAL = "taboolib/module/incision/testdyn/HotTarget"
        private const val MATCHER_BINARY = "$DYN_PKG.HotVersionMatcher"
        private const val MATCHER_INTERNAL = "taboolib/module/incision/testdyn/HotVersionMatcher"
        private const val DESK_BINARY = "$DYN_PKG.HotDesk"
        private const val DESK_INTERNAL = "taboolib/module/incision/testdyn/HotDesk"
    }

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        CanonicalBridge.bind(IncisionBridge::class.java)
        IncisionBridge.registerLocalDispatcher(TheatreDispatcher::class.java)
        TheatreDispatcher.clear()
        SurgeryRegistry.clear()
        BridgeClassLoader.INSTANCE.clear()
    }

    @AfterEach
    fun tearDown() {
        SurgeryRegistry.list().toList().forEach { it.heal() }
        TheatreDispatcher.clear()
        SurgeryRegistry.clear()
        BridgeClassLoader.INSTANCE.clear()
        IncisionBridge.unregisterLocalDispatcher(TheatreDispatcher::class.java.classLoader)
    }

    @Test
    @DisplayName("独立 URLClassLoader 跑通完整切面/谓词/Bodies/Accessor/Gate 分发，卸载后旧 ClassLoader GC 归零并由 v2 无缝接管")
    fun fullPipelineHotReloadReleasesOldClassLoaderAndLoadsV2() {
        val gate = DefaultIncisionGate(apiVersion = 2)

        // Phase 1 + 2: 在独立栈帧中运行 v1 全链路并卸载关闭 URLClassLoader，确保测试栈帧不残存强引用
        val v1LoaderRef = runSingleGenerationAndUnload(
            dir = tempDir.resolve("v1"),
            versionTag = "v1",
            secretValue = "s1",
            matcherVersion = "1.21.4",
            gate = gate,
        )

        // 循环触发 GC，断言全部 ClassValue / WeakHashMap / BridgeClassLoader / TheatreDispatcher 均无强引用泄漏
        assertTrue(
            awaitClassLoaderCollected(v1LoaderRef),
            "v1 URLClassLoader 卸载关闭后未被 GC 回收，存在静态缓存或注册表强引用泄漏",
        )

        // Phase 3: 使用完全相同的类名加载 v2，验证 Bodies / PredCompiler / PredOps / Accessor / VersionMatchers 无缝接管
        val v2LoaderRef = runSingleGenerationAndUnload(
            dir = tempDir.resolve("v2"),
            versionTag = "v2",
            secretValue = "s2",
            matcherVersion = "1.21.5",
            gate = gate,
        )

        assertTrue(
            awaitClassLoaderCollected(v2LoaderRef),
            "v2 URLClassLoader 卸载关闭后未被 GC 回收",
        )
    }

    @Test
    @DisplayName("两个并存的独立 URLClassLoader 加载同名目标类时，PredOps 与 IncisionAccessor 各自隔离且均可回收")
    fun concurrentIsolatedClassLoadersDoNotCrossContaminateCaches() {
        val (ref1, ref2) = runDualIsolatedLoadersAndUnload(
            dir1 = tempDir.resolve("dual-a"),
            dir2 = tempDir.resolve("dual-b"),
        )
        assertTrue(awaitClassLoaderCollected(ref1), "隔离加载器 A 未被 GC 回收")
        assertTrue(awaitClassLoaderCollected(ref2), "隔离加载器 B 未被 GC 回收")
    }

    /** 在独立栈帧中执行一代插件的完整加载、缓存预热、SPLICE+谓词+Bodies 分发、卸载与关闭。 */
    private fun runSingleGenerationAndUnload(
        dir: Path,
        versionTag: String,
        secretValue: String,
        matcherVersion: String,
        gate: DefaultIncisionGate,
    ): WeakReference<ClassLoader> {
        val targetBytes = generateHotTargetBytes(versionTag, secretValue)
        val matcherBytes = generateVersionMatcherBytes(matcherVersion)
        val deskBytes = generateDeskBytes()

        writeClassFile(dir, TARGET_INTERNAL, targetBytes)
        writeClassFile(dir, MATCHER_INTERNAL, matcherBytes)
        writeClassFile(dir, DESK_INTERNAL, deskBytes)

        val cl = ChildFirstUrlClassLoader(arrayOf(dir.toUri().toURL()), javaClass.classLoader, "$DYN_PKG.")
        val clRef = WeakReference<ClassLoader>(cl)
        val ctx = PluginContext(Any(), "hot-plugin-$versionTag", cl)

        try {
            val targetCls = cl.loadClass(TARGET_BINARY)
            val deskCls = cl.loadClass(DESK_BINARY)
            assertSame(cl, targetCls.classLoader)
            assertSame(cl, deskCls.classLoader)

            val targetInstance = targetCls.getDeclaredConstructor().newInstance()

            // 1. 触发 IncisionAccessor ClassValue 字段与方法缓存
            assertEquals(secretValue, IncisionAccessor.fieldGet<String>(targetInstance, targetCls, "secret"))
            IncisionAccessor.fieldSet(targetInstance, targetCls, "secret", "$secretValue-updated")
            assertEquals("$secretValue-updated", IncisionAccessor.fieldGet<String>(targetInstance, targetCls, "secret"))
            assertEquals(
                "$versionTag:direct:$secretValue-updated",
                IncisionAccessor.invoke<String>(targetInstance, targetCls, "greet", "(Ljava/lang/String;)Ljava/lang/String;", arrayOf("direct")),
            )

            // 2. 触发 IncisionBridge.accessFields 弱缓存
            assertEquals(
                "$secretValue-updated",
                IncisionBridge.accessFieldGet(targetInstance, targetCls, "secret", "Ljava/lang/String;"),
            )

            // 3. 触发 VersionMatchers ClassValue 缓存
            val matcher = VersionMatchers.resolve(MATCHER_BINARY, cl)
            assertEquals(matcherVersion, matcher.current())

            // 4. 触发 PredCompiler 子 ClassLoader 缓存 + PredOps 按 ClassLoader 弱缓存
            val compiledPredicate = PredCompiler.compile(
                "args[0] == \"$versionTag-go\" && this is $TARGET_BINARY",
                AdviceCtx("hot-pred-$versionTag", cl),
            )
            assertSame(targetCls, PredOps.resolveType(TARGET_BINARY, cl))

            // 5. 触发 BodiesClassGenerator + BridgeClassLoader + TheatreDispatcher.bodyInvokerCache
            val bodiesName = BridgeClassLoader.bodiesClassName(TARGET_INTERNAL)
            val bodiesBytes = BodiesClassGenerator.generate(
                targetBytes,
                TARGET_INTERNAL,
                setOf("greet" to "(Ljava/lang/String;)Ljava/lang/String;"),
            )
            assertNotNull(bodiesBytes)
            BridgeClassLoader.INSTANCE.registerDelegate(cl)
            val definedBodies = BridgeClassLoader.INSTANCE.defineBodies(bodiesName, bodiesBytes!!, cl)
            assertNotNull(definedBodies)

            val coord = MethodCoordinate(TARGET_INTERNAL, "greet", "(Ljava/lang/String;)Ljava/lang/String;")
            val entry = AdviceEntry(
                id = "hot-plugin#$versionTag",
                kind = AdviceKind.SPLICE,
                target = coord,
                priority = 10,
                handler = { theatre ->
                    val orig = theatre.resume.proceed()
                    "$versionTag-wrapped:$orig"
                },
                compiledPredicate = compiledPredicate,
                predicateSource = "args[0] == \"$versionTag-go\" && this is $TARGET_BINARY",
                pluginName = "hot-plugin-$versionTag",
                classLoader = WeakReference(cl),
            )

            ScopedContext.runWith(ctx) {
                AutoHealHandler.bindPluginContext(ctx)
                TheatreDispatcher.register(entry)
                SurgeryRegistry.register(entry.id, SutureImpl(entry.id, listOf(coord), deskCls.kotlin, listOf(entry)))
                gate.register(
                    coord.signature,
                    object : AdviceProxy {
                        override val incisionId: String = entry.id
                        override val kind: String = "LEAD"
                        override val priority: Int = 10
                        override val pluginName: String = "hot-plugin-$versionTag"
                        override fun classLoader(): ClassLoader = cl
                        override fun invoke(targetSignature: String, self: Any?, args: Array<Any?>): Any? = versionTag
                    },
                )
            }

            // 6. 在 TCCL=cl 下跑通完整 SPLICE 分发（谓词命中 -> proceed() 调用 side-car bodies -> 读私有字段）
            val prevTccl = Thread.currentThread().contextClassLoader
            Thread.currentThread().contextClassLoader = cl
            try {
                val matched = TheatreDispatcher.dispatch("${coord.signature}@SPLICE", targetInstance, arrayOf("$versionTag-go"))
                assertEquals("$versionTag-wrapped:$versionTag:$versionTag-go:$secretValue-updated", matched)

                // 谓词不命中时仍正常透传到原方法体
                val unmatched = TheatreDispatcher.dispatch("${coord.signature}@SPLICE", targetInstance, arrayOf("skip"))
                assertEquals("$versionTag:skip:$secretValue-updated", unmatched)

                assertNotNull(TheatreDispatcher.resolveBodyInvoker(coord.signature, cl))
            } finally {
                Thread.currentThread().contextClassLoader = prevTccl
            }
        } finally {
            // 卸载并彻底关闭 URLClassLoader
            ctx.close()
            gate.healByClassLoader(cl)
            AutoHealHandler.healByClassLoader(cl)
            assertNull(TheatreDispatcher.findChain(MethodCoordinate(TARGET_INTERNAL, "greet", "(Ljava/lang/String;)Ljava/lang/String;")))
            cl.close()
        }
        return clRef
    }

    private fun runDualIsolatedLoadersAndUnload(dir1: Path, dir2: Path): Pair<WeakReference<ClassLoader>, WeakReference<ClassLoader>> {
        writeClassFile(dir1, TARGET_INTERNAL, generateHotTargetBytes("dual1", "sec1"))
        writeClassFile(dir2, TARGET_INTERNAL, generateHotTargetBytes("dual2", "sec2"))

        val cl1 = ChildFirstUrlClassLoader(arrayOf(dir1.toUri().toURL()), javaClass.classLoader, "$DYN_PKG.")
        val cl2 = ChildFirstUrlClassLoader(arrayOf(dir2.toUri().toURL()), javaClass.classLoader, "$DYN_PKG.")
        val ref1 = WeakReference<ClassLoader>(cl1)
        val ref2 = WeakReference<ClassLoader>(cl2)

        try {
            val cls1 = cl1.loadClass(TARGET_BINARY)
            val cls2 = cl2.loadClass(TARGET_BINARY)
            assertNotSame(cls1, cls2)
            assertSame(cls1, PredOps.resolveType(TARGET_BINARY, cl1))
            assertSame(cls2, PredOps.resolveType(TARGET_BINARY, cl2))

            val obj1 = cls1.getDeclaredConstructor().newInstance()
            val obj2 = cls2.getDeclaredConstructor().newInstance()
            assertEquals("sec1", IncisionAccessor.fieldGet<String>(obj1, cls1, "secret"))
            assertEquals("sec2", IncisionAccessor.fieldGet<String>(obj2, cls2, "secret"))
            assertEquals("sec1", IncisionBridge.accessFieldGet(obj1, cls1, "secret", "Ljava/lang/String;"))
            assertEquals("sec2", IncisionBridge.accessFieldGet(obj2, cls2, "secret", "Ljava/lang/String;"))
        } finally {
            cl1.close()
            cl2.close()
        }
        return ref1 to ref2
    }

    private fun awaitClassLoaderCollected(ref: WeakReference<ClassLoader>): Boolean {
        for (i in 0 until 40) {
            if (ref.get() == null) return true
            // 触发轻量内存压力促使 JVM 清理弱键/ClassValue/Metaspace
            @Suppress("UNUSED_VARIABLE")
            val pressure = ByteArray(1024 * 1024)
            System.gc()
            @Suppress("DEPRECATION")
            System.runFinalization()
            if (ref.get() == null) return true
            Thread.sleep(25)
        }
        return ref.get() == null
    }

    private fun writeClassFile(root: Path, internalName: String, bytes: ByteArray) {
        val file = root.resolve("$internalName.class")
        Files.createDirectories(file.parent)
        Files.write(file, bytes)
    }

    /** 生成包含私有字段 secret 与实例方法 greet(String): String 的目标类字节码。 */
    private fun generateHotTargetBytes(versionTag: String, secretValue: String): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, TARGET_INTERNAL, null, "java/lang/Object", null)
        cw.visitField(Opcodes.ACC_PRIVATE, "secret", "Ljava/lang/String;", null, null).visitEnd()

        val init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
        init.visitCode()
        init.visitVarInsn(Opcodes.ALOAD, 0)
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        init.visitVarInsn(Opcodes.ALOAD, 0)
        init.visitLdcInsn(secretValue)
        init.visitFieldInsn(Opcodes.PUTFIELD, TARGET_INTERNAL, "secret", "Ljava/lang/String;")
        init.visitInsn(Opcodes.RETURN)
        init.visitMaxs(2, 1)
        init.visitEnd()

        // public String greet(String arg) { return "<versionTag>:" + arg + ":" + this.secret; }
        val greet = cw.visitMethod(Opcodes.ACC_PUBLIC, "greet", "(Ljava/lang/String;)Ljava/lang/String;", null, null)
        greet.visitCode()
        greet.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder")
        greet.visitInsn(Opcodes.DUP)
        greet.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false)
        greet.visitLdcInsn("$versionTag:")
        greet.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
        greet.visitVarInsn(Opcodes.ALOAD, 1)
        greet.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
        greet.visitLdcInsn(":")
        greet.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
        greet.visitVarInsn(Opcodes.ALOAD, 0)
        greet.visitFieldInsn(Opcodes.GETFIELD, TARGET_INTERNAL, "secret", "Ljava/lang/String;")
        greet.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
        greet.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false)
        greet.visitInsn(Opcodes.ARETURN)
        greet.visitMaxs(3, 2)
        greet.visitEnd()

        cw.visitEnd()
        return cw.toByteArray()
    }

    /** 生成实现 VersionMatcher 接口的自定义匹配器类字节码。 */
    private fun generateVersionMatcherBytes(version: String): ByteArray {
        val iface = VersionMatcher::class.java.name.replace('.', '/')
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, MATCHER_INTERNAL, null, "java/lang/Object", arrayOf(iface))

        val init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
        init.visitCode()
        init.visitVarInsn(Opcodes.ALOAD, 0)
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        init.visitInsn(Opcodes.RETURN)
        init.visitMaxs(1, 1)
        init.visitEnd()

        val cur = cw.visitMethod(Opcodes.ACC_PUBLIC, "current", "()Ljava/lang/String;", null, null)
        cur.visitCode()
        cur.visitLdcInsn(version)
        cur.visitInsn(Opcodes.ARETURN)
        cur.visitMaxs(1, 1)
        cur.visitEnd()

        cw.visitEnd()
        return cw.toByteArray()
    }

    /** 生成带 @SurgeryDesk 与 INSTANCE 字段的 holder 类字节码。 */
    private fun generateDeskBytes(): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, DESK_INTERNAL, null, "java/lang/Object", null)
        cw.visitAnnotation("L${SurgeryDesk::class.java.name.replace('.', '/')};", true).visitEnd()
        cw.visitField(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
            "INSTANCE",
            "L$DESK_INTERNAL;",
            null,
            null,
        ).visitEnd()

        val init = cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null)
        init.visitCode()
        init.visitVarInsn(Opcodes.ALOAD, 0)
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        init.visitInsn(Opcodes.RETURN)
        init.visitMaxs(1, 1)
        init.visitEnd()

        val clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
        clinit.visitCode()
        clinit.visitTypeInsn(Opcodes.NEW, DESK_INTERNAL)
        clinit.visitInsn(Opcodes.DUP)
        clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, DESK_INTERNAL, "<init>", "()V", false)
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, DESK_INTERNAL, "INSTANCE", "L$DESK_INTERNAL;")
        clinit.visitInsn(Opcodes.RETURN)
        clinit.visitMaxs(2, 0)
        clinit.visitEnd()

        cw.visitEnd()
        return cw.toByteArray()
    }

    /** 对动态测试包启用 child-first 隔离加载，其余依赖委托父加载器。 */
    private class ChildFirstUrlClassLoader(
        urls: Array<URL>,
        parent: ClassLoader,
        private val isolatedPrefix: String,
    ) : URLClassLoader(urls, parent) {

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (!name.startsWith(isolatedPrefix)) {
                return super.loadClass(name, resolve)
            }
            synchronized(getClassLoadingLock(name)) {
                val loaded = findLoadedClass(name) ?: findClass(name)
                if (resolve) resolveClass(loaded)
                return loaded
            }
        }
    }
}

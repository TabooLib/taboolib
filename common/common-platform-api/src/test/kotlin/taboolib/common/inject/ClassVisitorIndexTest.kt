package taboolib.common.inject

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.tabooproject.reflex.ClassField
import org.tabooproject.reflex.ClassMethod
import org.tabooproject.reflex.ReflexClass
import org.tabooproject.reflex.index.ClassIndexWriter
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.io.getClasses
import taboolib.common.io.getClassesWithAnnotation
import taboolib.common.io.getClassesWithAnyAnnotation
import taboolib.common.io.getPluginClassIndex
import taboolib.common.platform.PlatformFactory
import taboolib.common.runtime.PluginContext
import java.io.File
import java.io.FileOutputStream
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

class ClassVisitorIndexTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `indexed empty bytecode identifies the jar and entry before ASM`() {
        val source = File(tempDir, "indexed.jar")
        val path = "com/example/Empty.class"
        JarOutputStream(source.outputStream()).use { out ->
            out.putNextEntry(JarEntry(path))
            out.write(makeSimpleClass("com/example/Empty", classAnnos = listOf("Lcom/example/Marker;")))
        }
        ClassIndexWriter.appendToJar(source, ClassVisitorHandler.INDEX_ENTRY)
        val jar = File(tempDir, "broken-plugin.jar")
        JarFile(source).use { original ->
            JarOutputStream(jar.outputStream()).use { out ->
                val index = original.getJarEntry(ClassVisitorHandler.INDEX_ENTRY)
                out.putNextEntry(JarEntry(index.name))
                original.getInputStream(index).use { it.copyTo(out) }
                out.putNextEntry(JarEntry(path))
            }
        }
        val scanFailure = assertThrows(IllegalStateException::class.java) {
            jar.toURI().toURL().getClasses(javaClass.classLoader)
        }
        assertTrue(scanFailure.message.orEmpty().contains("${jar.name}!/$path"))
        PluginContext("Broken", "1.0", tempDir, jar, javaClass.classLoader, Any()).use { ctx ->
            val ex = assertThrows(IllegalStateException::class.java) {
                getClassesWithAnnotation("com.example.Marker", ctx)
            }
            assertTrue(ex.message.orEmpty().contains(jar.name))
            assertTrue(ex.message.orEmpty().contains(path))
        }
    }

    @Test
    fun `chinese config annotation survives two plugin contexts`() {
        val jar = File(tempDir, "config.jar")
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "demo/ConfigHolder", null, "java/lang/Object", null)
        val field = cw.visitField(Opcodes.ACC_PUBLIC, "settings", "Ljava/lang/String;", null, null)
        field.visitAnnotation("Ldemo/Config;", true).apply {
            visit("value", "测试.yml")
            visitEnd()
        }
        field.visitEnd()
        cw.visitEnd()
        JarOutputStream(jar.outputStream()).use { out ->
            out.putNextEntry(JarEntry("demo/ConfigHolder.class"))
            out.write(cw.toByteArray())
        }
        ClassIndexWriter.appendToJar(jar, ClassVisitorHandler.INDEX_ENTRY)
        repeat(2) {
            PluginContext("Config", "1.0", tempDir, jar, javaClass.classLoader, Any()).use { ctx ->
                val cls = getClassesWithAnyAnnotation("demo.Config", ctx).single()
                assertEquals("测试.yml", cls.structure.fields.single().annotations.single().property("value", ""))
            }
        }
    }

    @Test
    fun `missing compile-time index fails fast without runtime scan fallback`() {
        val rawJar = File(tempDir, "no-index-plugin.jar")
        JarOutputStream(FileOutputStream(rawJar)).use { jos ->
            jos.putNextEntry(JarEntry("com/noindex/Plain.class"))
            jos.write(makeSimpleClass("com/noindex/Plain"))
            jos.closeEntry()
        }
        URLClassLoader(arrayOf(rawJar.toURI().toURL()), javaClass.classLoader).use { cl ->
            val ctx = PluginContext("NoIndex", "1.0", tempDir, rawJar, cl, Any())
            try {
                val ex = assertThrows(IllegalStateException::class.java) {
                    ClassVisitorHandler.getPluginIndex(ctx)
                }
                assertTrue(ex.message!!.contains(ClassVisitorHandler.INDEX_ENTRY))
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `custom ClassVisitor works both legacy undeclared and targeted O(1) without touching unrelated classes`() {
        val jar = File(tempDir, "custom-visitor-plugin.jar")
        JarOutputStream(FileOutputStream(jar)).use { jos ->
            jos.putNextEntry(JarEntry("com/cvtest/TaggedService.class"))
            jos.write(makeSimpleClass(
                internalName = "com/cvtest/TaggedService",
                classAnnos = listOf("Lcom/cvtest/MyCustomTag;"),
                fieldAnnos = listOf("Lcom/cvtest/MyFieldTag;"),
                methodAnnos = listOf("Lcom/cvtest/MyMethodTag;"),
            ))
            jos.closeEntry()

            jos.putNextEntry(JarEntry("com/cvtest/SubHandler.class"))
            jos.write(makeSimpleClass(
                internalName = "com/cvtest/SubHandler",
                interfaces = listOf("com/cvtest/BaseHandler"),
            ))
            jos.closeEntry()

            // 大量无关业务类：声明过滤目标的 Visitor 绝不应访问到它们
            for (i in 1..20) {
                jos.putNextEntry(JarEntry("com/cvtest/UnrelatedBiz_$i.class"))
                jos.write(makeSimpleClass("com/cvtest/UnrelatedBiz_$i"))
                jos.closeEntry()
            }
        }
        ClassIndexWriter.appendToJar(jar, ClassVisitorHandler.INDEX_ENTRY)

        URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
            val ctx = PluginContext("CustomVisitorDemo", "1.0", tempDir, jar, cl, Any())
            try {
                // 1. 声明了精确过滤目标的自定义 ClassVisitor（类/字段/方法注解 + 超类型）
                val targetedClassVisits = ArrayList<String>()
                val targetedFieldVisits = ArrayList<String>()
                val targetedMethodVisits = ArrayList<String>()
                val targetedSuperVisits = ArrayList<String>()

                ClassVisitorHandler.register(object : ClassVisitor(0) {
                    override fun getLifeCycle(): LifeCycle = LifeCycle.ENABLE
                    override fun targetClassAnnotations(): Set<String> = setOf("com.cvtest.MyCustomTag")
                    override fun visitStart(clazz: ReflexClass) {
                        targetedClassVisits += clazz.name!!
                    }
                }, ctx)
                ClassVisitorHandler.register(object : ClassVisitor(0) {
                    override fun getLifeCycle(): LifeCycle = LifeCycle.ENABLE
                    override fun targetFieldAnnotations(): Set<String> = setOf("com.cvtest.MyFieldTag")
                    override fun visit(field: ClassField, owner: ReflexClass) {
                        targetedFieldVisits += "${owner.name}#${field.name}"
                    }
                }, ctx)
                ClassVisitorHandler.register(object : ClassVisitor(0) {
                    override fun getLifeCycle(): LifeCycle = LifeCycle.ENABLE
                    override fun targetMethodAnnotations(): Set<String> = setOf("com.cvtest.MyMethodTag")
                    override fun visit(method: ClassMethod, owner: ReflexClass) {
                        targetedMethodVisits += "${owner.name}#${method.name}"
                    }
                }, ctx)
                ClassVisitorHandler.register(object : ClassVisitor(0) {
                    override fun getLifeCycle(): LifeCycle = LifeCycle.ENABLE
                    override fun targetSuperTypes(): Set<String> = setOf("com.cvtest.BaseHandler")
                    override fun visitStart(clazz: ReflexClass) {
                        targetedSuperVisits += clazz.name!!
                    }
                }, ctx)

                ClassVisitorHandler.injectAll(LifeCycle.ENABLE, ctx)

                assertEquals(listOf("com.cvtest.TaggedService"), targetedClassVisits)
                assertEquals(listOf("com.cvtest.TaggedService#f"), targetedFieldVisits)
                assertEquals(listOf("com.cvtest.TaggedService#m"), targetedMethodVisits)
                assertEquals(listOf("com.cvtest.SubHandler"), targetedSuperVisits)

                // 验证 ClassVisitorHandler 与 ProjectIndex 共享单源索引与 ReflexClass 缓存
                assertSame(ClassVisitorHandler.getPluginIndex(ctx), getPluginClassIndex(ctx))
                val viaUserApi = getClassesWithAnnotation("com.cvtest.MyCustomTag", ctx)
                assertEquals(listOf("com.cvtest.TaggedService"), viaUserApi.map { it.name })

                // 2. 传统不声明过滤目标的自定义 ClassVisitor 依然 100% 兼容并收到全部插件类
                val legacyVisits = ArrayList<String>()
                ClassVisitorHandler.register(object : ClassVisitor(0) {
                    override fun getLifeCycle(): LifeCycle = LifeCycle.ACTIVE
                    override fun visitStart(clazz: ReflexClass) {
                        if (clazz.name!!.startsWith("com.cvtest.")) {
                            legacyVisits += clazz.name!!
                        }
                    }
                }, ctx)

                ClassVisitorHandler.injectAll(LifeCycle.ACTIVE, ctx)

                assertEquals(22, legacyVisits.size)
                assertTrue("com.cvtest.TaggedService" in legacyVisits)
                assertTrue("com.cvtest.UnrelatedBiz_20" in legacyVisits)

                ClassVisitorHandler.injectAll(LifeCycle.DISABLE, ctx)
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `delayTo annotation defers visitor execution to target lifecycle`() {
        val jar = File(tempDir, "delay-to-plugin.jar")
        JarOutputStream(FileOutputStream(jar)).use { jos ->
            val cw = ClassWriter(0)
            cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "com/delaytest/DelayedHook", null, "java/lang/Object", null)
            cw.visitAnnotation("Lcom/delaytest/CustomHook;", true).visitEnd()
            cw.visitAnnotation("Ltaboolib/common/platform/DelayTo;", true).apply {
                visitEnum("value", "Ltaboolib/common/LifeCycle;", "ACTIVE")
                visitEnd()
            }
            cw.visitEnd()
            jos.putNextEntry(JarEntry("com/delaytest/DelayedHook.class"))
            jos.write(cw.toByteArray())
            jos.closeEntry()
        }
        ClassIndexWriter.appendToJar(jar, ClassVisitorHandler.INDEX_ENTRY)

        URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
            val ctx = PluginContext("DelayTest", "1.0", tempDir, jar, cl, Any())
            try {
                val timeline = ArrayList<String>()
                val unrelatedVisits = ArrayList<String>()
                ClassVisitorHandler.register(object : ClassVisitor(0) {
                    override fun getLifeCycle(): LifeCycle = LifeCycle.LOAD
                    override fun targetClassAnnotations(): Set<String> = setOf("com.delaytest.CustomHook")
                    override fun visitStart(clazz: ReflexClass) {
                        timeline += "visited:${TabooLib.getCurrentLifeCycle()}:${clazz.name}"
                    }
                }, ctx)
                ClassVisitorHandler.register(object : ClassVisitor(0) {
                    override fun getLifeCycle(): LifeCycle = LifeCycle.LOAD
                    override fun targetClassAnnotations(): Set<String> = setOf("com.delaytest.UnrelatedHook")
                    override fun visitStart(clazz: ReflexClass) {
                        unrelatedVisits += clazz.name!!
                    }
                }, ctx)

                ClassVisitorHandler.injectAll(LifeCycle.LOAD, ctx)
                assertTrue(timeline.isEmpty(), "@DelayTo(ACTIVE) class must not run at LOAD")

                ClassVisitorHandler.injectAll(LifeCycle.ENABLE, ctx)
                assertTrue(timeline.isEmpty(), "@DelayTo(ACTIVE) class must not run at ENABLE")

                ClassVisitorHandler.injectAll(LifeCycle.ACTIVE, ctx)
                assertEquals(1, timeline.size, "@DelayTo(ACTIVE) class must replay when reaching ACTIVE")
                assertTrue(timeline[0].endsWith("com.delaytest.DelayedHook"))
                assertTrue(unrelatedVisits.isEmpty(), "Unrelated targeted visitor must not receive @DelayTo replay")

                ClassVisitorHandler.injectAll(LifeCycle.DISABLE, ctx)
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `exception in field visit does not abort method visit or visitEnd`() {
        val jar = File(tempDir, "fault-isolation-plugin.jar")
        JarOutputStream(FileOutputStream(jar)).use { jos ->
            jos.putNextEntry(JarEntry("com/faulttest/FaultyHolder.class"))
            jos.write(makeSimpleClass(
                internalName = "com/faulttest/FaultyHolder",
                classAnnos = listOf("Lcom/faulttest/Marker;"),
                fieldAnnos = listOf("Lcom/faulttest/FieldTag;"),
                methodAnnos = listOf("Lcom/faulttest/MethodTag;"),
            ))
            jos.closeEntry()
        }
        ClassIndexWriter.appendToJar(jar, ClassVisitorHandler.INDEX_ENTRY)

        URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
            val ctx = PluginContext("FaultTest", "1.0", tempDir, jar, cl, Any())
            try {
                val events = ArrayList<String>()
                ClassVisitorHandler.register(object : ClassVisitor(0) {
                    override fun getLifeCycle(): LifeCycle = LifeCycle.ENABLE
                    override fun targetClassAnnotations(): Set<String> = setOf("com.faulttest.Marker")
                    override fun visitStart(clazz: ReflexClass) {
                        events += "start"
                    }
                    override fun visit(field: ClassField, owner: ReflexClass) {
                        events += "field:${field.name}"
                        error("simulated field error")
                    }
                    override fun visit(method: ClassMethod, owner: ReflexClass) {
                        events += "method:${method.name}"
                    }
                    override fun visitEnd(clazz: ReflexClass) {
                        events += "end"
                    }
                }, ctx)

                ClassVisitorHandler.injectAll(LifeCycle.ENABLE, ctx)
                assertEquals(listOf("start", "field:f", "method:m", "end"), events)
                ClassVisitorHandler.injectAll(LifeCycle.DISABLE, ctx)
            } finally {
                ctx.close()
            }
        }
    }

    private fun makeSimpleClass(
        internalName: String,
        superName: String = "java/lang/Object",
        interfaces: List<String> = emptyList(),
        classAnnos: List<String> = emptyList(),
        fieldAnnos: List<String> = emptyList(),
        methodAnnos: List<String> = emptyList(),
    ): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC,
            internalName,
            null,
            superName,
            if (interfaces.isEmpty()) null else interfaces.toTypedArray(),
        )
        classAnnos.forEach { cw.visitAnnotation(it, true).visitEnd() }
        if (fieldAnnos.isNotEmpty()) {
            val fv = cw.visitField(Opcodes.ACC_PUBLIC, "f", "Ljava/lang/String;", null, null)
            fieldAnnos.forEach { fv.visitAnnotation(it, true).visitEnd() }
            fv.visitEnd()
        }
        if (methodAnnos.isNotEmpty()) {
            val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "m", "()V", null, null)
            methodAnnos.forEach { mv.visitAnnotation(it, true).visitEnd() }
            mv.visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
    }
}

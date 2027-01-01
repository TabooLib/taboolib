package taboolib.common.io

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.tabooproject.reflex.index.ClassIndexWriter
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.io.File
import java.io.FileOutputStream
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

@Retention(AnnotationRetention.RUNTIME)
annotation class SampleClassTag

@Retention(AnnotationRetention.RUNTIME)
annotation class SampleMethodTag

interface SampleBaseService

class ProjectIndexTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `plugin shadows core metadata and subtype queries traverse both layers`() {
        fun index(vararg classes: ByteArray) = ClassIndexWriter().let { writer ->
            classes.forEach { writer.addClass(it) }
            org.tabooproject.reflex.index.ClassIndex.read(writer.toByteArray())
        }
        val core = index(makeSimpleClass("test/Base", superName = "test/Root"),
            makeSimpleClass("test/Shadow", superName = "test/Base", classAnnos = listOf("Ltest/Old;")))
        val plugin = index(makeSimpleClass("test/Shadow", methodAnnos = listOf("Ltest/New;")),
            makeSimpleClass("test/Leaf", superName = "test/Base"))
        val view = taboolib.common.inject.ContextClassIndex(core, plugin)
        assertTrue(view.classesWithClassAnnotation("test.Old").isEmpty())
        assertEquals(setOf("test.Shadow"), view.classesWithMethodAnnotation("test.New"))
        assertEquals(setOf("test.Base", "test.Leaf"), view.subTypesOf("test.Root"))
        assertEquals(setOf("test.Base", "test.Shadow", "test.Leaf"), view.allClassNames)
    }

    @Test
    fun `getPluginClassIndex fails fast when compile-time index is absent`() {
        val rawJar = File(tempDir, "no-index.jar")
        JarOutputStream(FileOutputStream(rawJar)).use { jos ->
            jos.putNextEntry(JarEntry("com/demo/Plain.class"))
            jos.write(makeSimpleClass("com/demo/Plain"))
            jos.closeEntry()
        }
        URLClassLoader(arrayOf(rawJar.toURI().toURL()), javaClass.classLoader).use { cl ->
            val ctx = PluginContext("NoIndex", "1.0", tempDir, rawJar, cl, Any())
            try {
                val ex = assertThrows(IllegalStateException::class.java) {
                    PluginClassIndex.get(ctx)
                }
                assertTrue(ex.message!!.contains(TABOOLIB_INDEX_ENTRY))
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun `index query API resolves only matching classes lazily caches results and supports inline helpers`() {
        val jar = File(tempDir, "indexed-plugin.jar")
        val classTagDesc = "L${SampleClassTag::class.java.name.replace('.', '/')};"
        val methodTagDesc = "L${SampleMethodTag::class.java.name.replace('.', '/')};"
        val baseInternal = SampleBaseService::class.java.name.replace('.', '/')

        val writer = ClassIndexWriter(filter = { it.hasMetadata() })
        val taggedBytes = makeSimpleClass("com/idx/TaggedOne", classAnnos = listOf(classTagDesc))
        val methodTaggedBytes = makeSimpleClass("com/idx/MethodHolder", methodAnnos = listOf(methodTagDesc))
        val childBytes = makeSimpleClass("com/idx/ChildService", interfaces = listOf(baseInternal))
        val grandChildBytes = makeSimpleClass("com/idx/GrandChildService", superName = "com/idx/ChildService")
        val bareBytes = makeSimpleClass("com/idx/PlainBareData")

        writer.addClass(taggedBytes)
        writer.addClass(methodTaggedBytes)
        writer.addClass(childBytes)
        writer.addClass(grandChildBytes)
        writer.addClass(bareBytes)

        JarOutputStream(FileOutputStream(jar)).use { jos ->
            fun put(path: String, bytes: ByteArray) {
                jos.putNextEntry(JarEntry(path))
                jos.write(bytes)
                jos.closeEntry()
            }
            put("com/idx/TaggedOne.class", taggedBytes)
            put("com/idx/MethodHolder.class", methodTaggedBytes)
            put("com/idx/ChildService.class", childBytes)
            put("com/idx/GrandChildService.class", grandChildBytes)
            // 故意塞入损坏字节码的无关未索引类：若发生全包扫盘会立刻炸掉
            put("com/idx/PlainBareData.class", byteArrayOf(0x00, 0x01, 0x02, 0x03))
            put(TABOOLIB_INDEX_ENTRY, writer.toByteArray())
        }

        URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { cl ->
            val ctx = PluginContext("IndexedDemo", "1.0", tempDir, jar, cl, Any())
            try {
                val index = PluginClassIndex.get(ctx)
                assertFalse("com.idx.PlainBareData" in index, "Bare class without metadata must be excluded")
                assertEquals(4, index.size)

                ScopedContext.runWith(ctx) {
                    assertSame(index, runningClassIndex)

                    val byClassAnno = findClassesWithAnnotation<SampleClassTag>()
                    assertEquals(listOf("com.idx.TaggedOne"), byClassAnno.map { it.name })

                    val byAnyAnno = findClassesWithAnyAnnotation<SampleMethodTag>()
                    assertEquals(listOf("com.idx.MethodHolder"), byAnyAnno.map { it.name })

                    val subClasses = findSubClasses<SampleBaseService>()
                    assertEquals(
                        setOf("com.idx.ChildService", "com.idx.GrandChildService"),
                        subClasses.mapNotNull { it.name }.toSet(),
                    )

                    val batch = PluginClassIndex.resolveAll(listOf("com.idx.MethodHolder", "missing.Type", "com.idx.TaggedOne", "com.idx.MethodHolder"), ctx)
                    assertEquals(listOf(byAnyAnno.single(), byClassAnno.single(), byAnyAnno.single()), batch)
                    assertSame(batch.first(), batch.last())

                    // 二次查询直接复用缓存对象引用
                    val cachedAgain = PluginClassIndex.resolve("com.idx.TaggedOne", ctx)
                    assertSame(byClassAnno.single(), cachedAgain)

                    // 清理后重建索引与 ReflexClass 缓存
                    PluginClassIndex.clear(ctx)
                    val reloadedIndex = PluginClassIndex.get(ctx)
                    assertNotSame(index, reloadedIndex)
                    val reloadedClass = PluginClassIndex.resolve("com.idx.TaggedOne", ctx)
                    assertNotNull(reloadedClass)
                    assertNotSame(byClassAnno.single(), reloadedClass)
                }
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
        if (methodAnnos.isNotEmpty()) {
            val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null)
            methodAnnos.forEach { mv.visitAnnotation(it, true).visitEnd() }
            mv.visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
    }
}

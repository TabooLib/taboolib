package taboolib.verification.common

import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.ParameterContext
import org.junit.jupiter.api.extension.ParameterResolver
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.tabooproject.reflex.index.ClassIndexWriter
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.inject.ClassVisitorHandler
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.io.File
import java.io.FileOutputStream
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/**
 * JUnit 5 Extension：为每个测试方法提供自动隔离、自动清理的多插件沙箱 [CommonSandbox]。
 */
class CommonSandboxExtension : BeforeEachCallback, AfterEachCallback, ParameterResolver {

    private val storeKey = ExtensionContext.Namespace.create(CommonSandboxExtension::class.java)

    override fun beforeEach(context: ExtensionContext) {
        val dir = Files.createTempDirectory("tb-common-sandbox-").toFile()
        context.getStore(storeKey).put("sandbox", CommonSandbox(dir))
    }

    override fun afterEach(context: ExtensionContext) {
        val sandbox = context.getStore(storeKey).remove("sandbox", CommonSandbox::class.java)
        sandbox?.close()
    }

    override fun supportsParameter(parameterContext: ParameterContext, extensionContext: ExtensionContext): Boolean {
        return parameterContext.parameter.type == CommonSandbox::class.java
    }

    override fun resolveParameter(parameterContext: ParameterContext, extensionContext: ExtensionContext): Any {
        return extensionContext.getStore(storeKey).get("sandbox", CommonSandbox::class.java)
    }
}

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@ExtendWith(CommonSandboxExtension::class)
annotation class WithCommonSandbox

class CommonSandbox(val workDir: File) : AutoCloseable {

    private val mounted = ArrayList<MountedPlugin>()

    class MountedPlugin(
        val id: String,
        val jarFile: File,
        val classLoader: URLClassLoader,
        val ctx: PluginContext,
    ) : AutoCloseable {

        fun <T> scoped(block: () -> T): T {
            var result: Any? = null
            ScopedContext.runWith(ctx) { result = block() }
            @Suppress("UNCHECKED_CAST")
            return result as T
        }

        fun runLifeCycle(lifeCycle: LifeCycle) {
            TabooLib.lifeCycle(lifeCycle, ctx)
        }

        fun bootTo(target: LifeCycle) {
            for (lc in LifeCycle.values()) {
                if (lc == LifeCycle.NONE) continue
                TabooLib.lifeCycle(lc, ctx)
                if (lc == target) break
            }
        }

        override fun close() {
            runCatching { ctx.close() }
            runCatching { classLoader.close() }
        }
    }

    class JarBuilder {
        internal val entries = LinkedHashMap<String, ByteArray>()

        fun addEmptyClass(
            internalName: String,
            superName: String = "java/lang/Object",
            interfaces: List<String> = emptyList(),
            classAnnos: List<String> = emptyList(),
            fieldAnnos: List<String> = emptyList(),
            methodAnnos: List<String> = emptyList(),
        ) {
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
                val fv = cw.visitField(Opcodes.ACC_PUBLIC, "sampleField", "Ljava/lang/String;", null, null)
                fieldAnnos.forEach { fv.visitAnnotation(it, true).visitEnd() }
                fv.visitEnd()
            }
            if (methodAnnos.isNotEmpty()) {
                val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "sampleMethod", "()V", null, null)
                methodAnnos.forEach { mv.visitAnnotation(it, true).visitEnd() }
                mv.visitEnd()
            }
            cw.visitEnd()
            entries["$internalName.class"] = cw.toByteArray()
        }

        fun addRawEntry(path: String, bytes: ByteArray) {
            entries[path] = bytes
        }
    }

    /** 构造一个带真实编译期 `META-INF/taboolib/index` 的隔离插件上下文。 */
    fun createPlugin(
        id: String,
        version: String = "1.0.0",
        withIndex: Boolean = true,
        configure: JarBuilder.() -> Unit = {},
    ): MountedPlugin {
        val builder = JarBuilder().apply(configure)
        val jarFile = File(workDir, "$id.jar")
        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            for ((path, bytes) in builder.entries) {
                jos.putNextEntry(JarEntry(path))
                jos.write(bytes)
                jos.closeEntry()
            }
        }
        if (withIndex) {
            ClassIndexWriter.appendToJar(jarFile, ClassVisitorHandler.INDEX_ENTRY)
        }
        val dataDir = File(workDir, "data-$id").apply { mkdirs() }
        val cl = URLClassLoader(arrayOf(jarFile.toURI().toURL()), javaClass.classLoader)
        val ctx = PluginContext(id, version, dataDir, jarFile, cl, Any())
        return MountedPlugin(id, jarFile, cl, ctx).also { mounted += it }
    }

    override fun close() {
        for (p in mounted.asReversed()) {
            p.close()
        }
        mounted.clear()
        workDir.deleteRecursively()
    }
}

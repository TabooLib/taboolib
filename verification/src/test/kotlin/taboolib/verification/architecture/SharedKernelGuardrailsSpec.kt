package taboolib.verification.architecture

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import taboolib.verification.kit.BytecodeAudit
import taboolib.verification.kit.VerificationIndex
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.jar.JarFile

/**
 * L1 6.5 共享核风控与防呆门禁（基于 ASM 9 字节码审计，随 `:verification:test` 自动执行）：
 *
 * 1. 五大平台内置底座服务禁止携带 `@Awake` / `@PlatformSide`，且 `PlatformAdapter` 必须保持无 `PluginContext` 状态单例；
 * 2. 全仓禁止无超时阻塞网络请求（禁用 `URL.openStream()` / `URL.readText()` / `URL.readBytes()`，网络 `URL.openConnection()` 必须同时设置 `connectTimeout` 与 `readTimeout`）；
 * 3. 全仓禁止继续引用已废弃的 `Exchanges`；
 * 4. 全仓 `KernelHostHandler` / `PlatformProvider` / `DevPluginReloader` SPI 描述符必须指向同 JAR 内合法公开无参构造实现类；
 * 5. 核心与平台模块禁止回退可空 `boundContext` 字段或平台侧静态 `PluginContext` 全局泄漏字段。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedKernelGuardrailsSpec {

    private val index = VerificationIndex.load()

    @Test
    fun `built-in platform services must not carry Awake or PlatformSide and adapters must be stateless`() {
        val violations = ArrayList<String>()
        for ((mod, jar) in index.moduleJars) {
            if (!mod.startsWith("platform-")) {
                continue
            }
            JarFile(jar).use { jf ->
                val entries = jf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !entry.name.endsWith(".class") || entry.name.startsWith("META-INF/")) {
                        continue
                    }
                    val internal = entry.name.removeSuffix(".class")
                    if (!isFrameworkClass(internal)) {
                        continue
                    }
                    val bytes = jf.getInputStream(entry).use { it.readBytes() }
                    val meta = inspectClassMeta(bytes)
                    if (meta.isAbstractOrInterface) {
                        continue
                    }
                    val matchedBuiltIn = meta.interfaces.filter { it in BUILT_IN_PLATFORM_SERVICES }
                    if (matchedBuiltIn.isEmpty()) {
                        continue
                    }
                    if (meta.hasAwake) {
                        violations += "$mod :: $internal implements $matchedBuiltIn but still carries @Awake (must be bound via PlatformFactory.bindPlatform)"
                    }
                    if (meta.hasPlatformSide) {
                        violations += "$mod :: $internal implements $matchedBuiltIn but still carries @PlatformSide"
                    }
                    if (PLATFORM_ADAPTER_INTERNAL in matchedBuiltIn && meta.hasPluginContextField) {
                        violations += "$mod :: $internal implements PlatformAdapter but holds a PluginContext field (must stay stateless singleton)"
                    }
                }
            }
        }
        assertTrue(violations.isEmpty()) {
            "Built-in platform service guardrail violations:\n${violations.joinToString("\n")}"
        }
    }

    @Test
    fun `framework modules must not perform unbounded blocking URL network IO`() {
        val violations = ArrayList<String>()
        for ((mod, jar) in index.moduleJars) {
            JarFile(jar).use { jf ->
                val entries = jf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !entry.name.endsWith(".class") || entry.name.startsWith("META-INF/")) {
                        continue
                    }
                    val internal = entry.name.removeSuffix(".class")
                    if (!isFrameworkClass(internal)) {
                        continue
                    }
                    val bytes = jf.getInputStream(entry).use { it.readBytes() }
                    inspectNetworkIo(mod, internal, bytes, violations)
                }
            }
        }
        assertTrue(violations.isEmpty()) {
            "Unbounded blocking URL network IO guardrail violations:\n${violations.joinToString("\n")}"
        }
    }

    @Test
    fun `no framework module may reference deprecated Exchanges`() {
        val violations = ArrayList<String>()
        for ((mod, jar) in index.moduleJars) {
            JarFile(jar).use { jf ->
                val entries = jf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !entry.name.endsWith(".class") || entry.name.startsWith("META-INF/")) {
                        continue
                    }
                    val internal = entry.name.removeSuffix(".class")
                    if (!isFrameworkClass(internal)) {
                        continue
                    }
                    if (internal == EXCHANGES_INTERNAL || internal.startsWith("$EXCHANGES_INTERNAL$")) {
                        continue
                    }
                    val summary = BytecodeAudit.inspectClass(jf.getInputStream(entry).use { it.readBytes() })
                    if (EXCHANGES_INTERNAL in summary.referencedOwners) {
                        violations += "$mod :: $internal still references deprecated $EXCHANGES_INTERNAL"
                    }
                }
            }
        }
        assertTrue(violations.isEmpty()) {
            "Deprecated Exchanges reference violations:\n${violations.joinToString("\n")}"
        }
    }

    @Test
    fun `all kernel and platform SPI descriptors resolve to valid concrete public classes`() {
        val allHierarchy = HashMap<String, Pair<String?, Set<String>>>()
        for ((_, jar) in index.moduleJars) {
            JarFile(jar).use { jf ->
                val entries = jf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !entry.name.endsWith(".class") || entry.name.startsWith("META-INF/")) {
                        continue
                    }
                    val internal = entry.name.removeSuffix(".class")
                    if (!isFrameworkClass(internal)) {
                        continue
                    }
                    val meta = inspectClassMeta(jf.getInputStream(entry).use { it.readBytes() })
                    allHierarchy[internal] = meta.superName to meta.interfaces
                }
            }
        }

        val violations = ArrayList<String>()
        for ((mod, jar) in index.moduleJars) {
            JarFile(jar).use { jf ->
                for ((serviceFqn, serviceInternal) in GUARDED_SPI_SERVICES) {
                    val entry = jf.getJarEntry("META-INF/services/$serviceFqn") ?: continue
                    val providers = BufferedReader(InputStreamReader(jf.getInputStream(entry), StandardCharsets.UTF_8)).use { reader ->
                        reader.readLines()
                            .map { it.substringBefore('#').trim() }
                            .filter { it.isNotEmpty() }
                    }
                    for (providerFqn in providers) {
                        val providerInternal = providerFqn.replace('.', '/')
                        val classEntry = jf.getJarEntry("$providerInternal.class")
                        if (classEntry == null) {
                            violations += "$mod :: SPI $serviceFqn lists missing class $providerFqn"
                            continue
                        }
                        val meta = inspectClassMeta(jf.getInputStream(classEntry).use { it.readBytes() })
                        if (!meta.isPublic || meta.isAbstractOrInterface) {
                            violations += "$mod :: SPI $serviceFqn provider $providerFqn must be public concrete class"
                        }
                        if (!meta.hasPublicNoArgCtor) {
                            violations += "$mod :: SPI $serviceFqn provider $providerFqn must declare a public no-arg constructor"
                        }
                        if (!implementsInterface(providerInternal, serviceInternal, allHierarchy)) {
                            violations += "$mod :: SPI $serviceFqn provider $providerFqn does not implement $serviceInternal"
                        }
                    }
                }
            }
        }
        assertTrue(violations.isEmpty()) {
            "SPI descriptor guardrail violations:\n${violations.joinToString("\n")}"
        }
    }

    private fun implementsInterface(
        startInternal: String,
        targetInterface: String,
        hierarchy: Map<String, Pair<String?, Set<String>>>,
    ): Boolean {
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(startInternal)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (!visited.add(current)) {
                continue
            }
            val (superName, ifaces) = hierarchy[current] ?: continue
            if (targetInterface in ifaces) {
                return true
            }
            for (iface in ifaces) {
                queue.add(iface)
            }
            if (superName != null && superName != "java/lang/Object") {
                queue.add(superName)
            }
        }
        return false
    }

    @Test
    fun `core and platform modules must not hold boundContext or static PluginContext fields`() {
        val violations = ArrayList<String>()
        for ((mod, jar) in index.moduleJars) {
            if (!isCoreOrPlatformModule(mod)) {
                continue
            }
            JarFile(jar).use { jf ->
                val entries = jf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !entry.name.endsWith(".class") || entry.name.startsWith("META-INF/")) {
                        continue
                    }
                    val internal = entry.name.removeSuffix(".class")
                    if (!isFrameworkClass(internal)) {
                        continue
                    }
                    val meta = inspectClassMeta(jf.getInputStream(entry).use { it.readBytes() })
                    if (meta.hasBoundContextField) {
                        violations += "$mod :: $internal declares forbidden legacy field 'boundContext'"
                    }
                    if (mod.startsWith("platform-") && meta.hasStaticPluginContextField) {
                        violations += "$mod :: $internal declares static PluginContext field in shared platform module"
                    }
                }
            }
        }
        assertTrue(violations.isEmpty()) {
            "PluginContext field isolation guardrail violations:\n${violations.joinToString("\n")}"
        }
    }

    private data class ClassMeta(
        val isPublic: Boolean,
        val isAbstractOrInterface: Boolean,
        val superName: String?,
        val interfaces: Set<String>,
        val hasAwake: Boolean,
        val hasPlatformSide: Boolean,
        val hasPublicNoArgCtor: Boolean,
        val hasPluginContextField: Boolean,
        val hasStaticPluginContextField: Boolean,
        val hasBoundContextField: Boolean,
    )

    private fun inspectClassMeta(bytecode: ByteArray): ClassMeta {
        var isPublic = false
        var isAbstractOrInterface = false
        var superNameValue: String? = null
        val interfaces = LinkedHashSet<String>()
        var hasAwake = false
        var hasPlatformSide = false
        var hasPublicNoArgCtor = false
        var hasPluginContextField = false
        var hasStaticPluginContextField = false
        var hasBoundContextField = false

        ClassReader(bytecode).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visit(
                version: Int,
                access: Int,
                name: String?,
                signature: String?,
                superName: String?,
                ifaces: Array<out String>?,
            ) {
                isPublic = (access and Opcodes.ACC_PUBLIC) != 0
                isAbstractOrInterface = (access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE or Opcodes.ACC_ANNOTATION)) != 0
                superNameValue = superName
                if (ifaces != null) {
                    interfaces.addAll(ifaces)
                }
            }

            override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor? {
                if (descriptor == AWAKE_DESC) {
                    hasAwake = true
                }
                if (descriptor == PLATFORM_SIDE_DESC) {
                    hasPlatformSide = true
                }
                return null
            }

            override fun visitField(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                value: Any?,
            ): FieldVisitor? {
                if (name == "boundContext") {
                    hasBoundContextField = true
                }
                if (descriptor == PLUGIN_CONTEXT_DESC) {
                    hasPluginContextField = true
                    if ((access and Opcodes.ACC_STATIC) != 0) {
                        hasStaticPluginContextField = true
                    }
                }
                return null
            }

            override fun visitMethod(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor {
                if (name == "<init>" && descriptor == "()V" && (access and Opcodes.ACC_PUBLIC) != 0) {
                    hasPublicNoArgCtor = true
                }
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitAnnotation(desc: String?, visible: Boolean): AnnotationVisitor? {
                        if (desc == AWAKE_DESC) {
                            hasAwake = true
                        }
                        if (desc == PLATFORM_SIDE_DESC) {
                            hasPlatformSide = true
                        }
                        return null
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)

        return ClassMeta(
            isPublic = isPublic,
            isAbstractOrInterface = isAbstractOrInterface,
            superName = superNameValue,
            interfaces = interfaces,
            hasAwake = hasAwake,
            hasPlatformSide = hasPlatformSide,
            hasPublicNoArgCtor = hasPublicNoArgCtor,
            hasPluginContextField = hasPluginContextField,
            hasStaticPluginContextField = hasStaticPluginContextField,
            hasBoundContextField = hasBoundContextField,
        )
    }

    private fun inspectNetworkIo(mod: String, internal: String, bytecode: ByteArray, violations: MutableList<String>) {
        ClassReader(bytecode).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor {
                var callsOpenStream = false
                var callsUrlReadHelper = false
                var callsOpenConnection = false
                var castsJarConnection = false
                var castsHttpConnection = false
                var callsClassLoaderResource = false
                var setsConnectTimeout = false
                var setsReadTimeout = false

                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitTypeInsn(opcode: Int, type: String?) {
                        if (opcode == Opcodes.CHECKCAST) {
                            if (type == "java/net/JarURLConnection") {
                                castsJarConnection = true
                            } else if (type == "java/net/HttpURLConnection" || type == "javax/net/ssl/HttpsURLConnection") {
                                castsHttpConnection = true
                            }
                        }
                    }

                    override fun visitMethodInsn(
                        opcode: Int,
                        owner: String?,
                        mname: String?,
                        desc: String?,
                        isInterface: Boolean,
                    ) {
                        if (owner == "java/net/URL" && mname == "openStream" && desc == "()Ljava/io/InputStream;") {
                            callsOpenStream = true
                        }
                        if (owner == "kotlin/io/TextStreamsKt" && (mname == "readText" || mname == "readBytes") && desc?.startsWith("(Ljava/net/URL;") == true) {
                            callsUrlReadHelper = true
                        }
                        if (owner == "java/net/URL" && mname == "openConnection") {
                            callsOpenConnection = true
                        }
                        if ((owner == "java/lang/ClassLoader" || owner == "java/lang/Class") && (mname == "getResource" || mname == "getResources")) {
                            callsClassLoaderResource = true
                        }
                        if (mname == "setConnectTimeout" && desc == "(I)V") {
                            setsConnectTimeout = true
                        }
                        if (mname == "setReadTimeout" && desc == "(I)V") {
                            setsReadTimeout = true
                        }
                    }

                    override fun visitEnd() {
                        if (callsOpenStream) {
                            violations += "$mod :: $internal.$name$descriptor calls URL.openStream() without timeouts"
                        }
                        if (callsUrlReadHelper) {
                            violations += "$mod :: $internal.$name$descriptor calls URL.readText()/readBytes() without timeouts"
                        }
                        val localResourceOnly = (castsJarConnection || callsClassLoaderResource) && !castsHttpConnection
                        if (callsOpenConnection && !localResourceOnly && (!setsConnectTimeout || !setsReadTimeout)) {
                            violations += "$mod :: $internal.$name$descriptor calls URL.openConnection() without setting both connectTimeout and readTimeout"
                        }
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    }

    private fun isCoreOrPlatformModule(mod: String): Boolean {
        return mod == "boot" || mod.startsWith("common-") || mod.startsWith("platform-")
    }

    private fun isFrameworkClass(internalName: String): Boolean {
        return internalName.startsWith("taboolib/") && !internalName.startsWith("taboolib/deps/")
    }

    companion object {
        private const val AWAKE_DESC = "Ltaboolib/common/platform/Awake;"
        private const val PLATFORM_SIDE_DESC = "Ltaboolib/common/platform/PlatformSide;"
        private const val PLUGIN_CONTEXT_DESC = "Ltaboolib/common/runtime/PluginContext;"
        private const val EXCHANGES_INTERNAL = "taboolib/platform/bukkit/Exchanges"
        private const val PLATFORM_ADAPTER_INTERNAL = "taboolib/common/platform/service/PlatformAdapter"

        private val BUILT_IN_PLATFORM_SERVICES = setOf(
            "taboolib/common/platform/service/PlatformIO",
            "taboolib/common/platform/service/PlatformExecutor",
            "taboolib/common/platform/service/PlatformListener",
            "taboolib/common/platform/service/PlatformCommand",
            PLATFORM_ADAPTER_INTERNAL,
        )

        private val GUARDED_SPI_SERVICES = linkedMapOf(
            "taboolib.common.runtime.kernel.KernelHostHandler" to "taboolib/common/runtime/kernel/KernelHostHandler",
            "taboolib.common.runtime.platform.PlatformProvider" to "taboolib/common/runtime/platform/PlatformProvider",
            "taboolib.common.dev.DevPluginReloader" to "taboolib/common/dev/DevPluginReloader",
        )
    }
}

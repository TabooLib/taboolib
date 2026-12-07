package taboolib.verification.kit

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import taboolib.loader.ModuleLoader
import java.io.File
import java.util.Locale
import java.util.jar.JarFile

/**
 * 公共 ASM 9 字节码审计工具，供 L1 架构不变量与 L2 真实重定位验证共享。
 */
object BytecodeAudit {

    const val JAVA_8_MAJOR = 52

    val FORBIDDEN_UNRELOCATED_PREFIXES = listOf(
        "kotlin/",
        "kotlinx/coroutines/",
        "org/tabooproject/",
        "taboolib/library/reflex/",
        "org/objectweb/asm/",
        "org/objectweb/asm9/",
    )

    data class ClassSummary(
        val majorVersion: Int,
        val isAbstractOrInterface: Boolean,
        val hasClinit: Boolean,
        val hasInject: Boolean,
        val hasAwake: Boolean,
        val hasSubscribeEvent: Boolean,
        val hasSchedule: Boolean,
        val hasConfigField: Boolean,
        val extendsClassVisitor: Boolean,
        val referencedOwners: Set<String>,
    )

    fun inspectClass(bytecode: ByteArray): ClassSummary {
        var majorVersion = 0
        var isAbstractOrInterface = false
        var hasClinit = false
        var hasInject = false
        var hasAwake = false
        var hasSubscribeEvent = false
        var hasSchedule = false
        var hasConfigField = false
        var extendsClassVisitor = false
        val owners = LinkedHashSet<String>()

        ClassReader(bytecode).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visit(
                version: Int,
                access: Int,
                name: String?,
                signature: String?,
                superName: String?,
                interfaces: Array<out String>?,
            ) {
                majorVersion = version and 0xFFFF
                isAbstractOrInterface = (access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE or Opcodes.ACC_ANNOTATION)) != 0
                if (superName != null) {
                    recordOwner(owners, superName)
                    if (superName == "taboolib/common/inject/ClassVisitor") {
                        extendsClassVisitor = true
                    }
                }
                interfaces?.forEach { recordOwner(owners, it) }
            }

            override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor? {
                recordDescriptor(owners, descriptor)
                if (descriptor == "Ltaboolib/common/Inject;") hasInject = true
                if (descriptor == "Ltaboolib/common/platform/Awake;") hasAwake = true
                return null
            }

            override fun visitField(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                value: Any?,
            ): FieldVisitor {
                recordDescriptor(owners, descriptor)
                return object : FieldVisitor(Opcodes.ASM9) {
                    override fun visitAnnotation(desc: String?, visible: Boolean): AnnotationVisitor? {
                        recordDescriptor(owners, desc)
                        if (desc == "Ltaboolib/module/configuration/Config;") hasConfigField = true
                        return null
                    }
                }
            }

            override fun visitMethod(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor {
                if (name == "<clinit>") hasClinit = true
                recordDescriptor(owners, descriptor)
                exceptions?.forEach { recordOwner(owners, it) }
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitAnnotation(desc: String?, visible: Boolean): AnnotationVisitor? {
                        recordDescriptor(owners, desc)
                        if (desc == "Ltaboolib/common/platform/Awake;") hasAwake = true
                        if (desc == "Ltaboolib/common/platform/event/SubscribeEvent;") hasSubscribeEvent = true
                        if (desc == "Ltaboolib/common/platform/Schedule;") hasSchedule = true
                        return null
                    }

                    override fun visitTypeInsn(opcode: Int, type: String?) {
                        recordOwner(owners, type)
                    }

                    override fun visitFieldInsn(opcode: Int, owner: String?, fname: String?, desc: String?) {
                        recordOwner(owners, owner)
                        recordDescriptor(owners, desc)
                    }

                    override fun visitMethodInsn(opcode: Int, owner: String?, mname: String?, desc: String?, isInterface: Boolean) {
                        recordOwner(owners, owner)
                        recordDescriptor(owners, desc)
                    }

                    override fun visitLdcInsn(value: Any?) {
                        if (value is Type) recordType(owners, value)
                    }

                    override fun visitTryCatchBlock(start: org.objectweb.asm.Label?, end: org.objectweb.asm.Label?, handler: org.objectweb.asm.Label?, type: String?) {
                        recordOwner(owners, type)
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)

        return ClassSummary(
            majorVersion = majorVersion,
            isAbstractOrInterface = isAbstractOrInterface,
            hasClinit = hasClinit,
            hasInject = hasInject,
            hasAwake = hasAwake,
            hasSubscribeEvent = hasSubscribeEvent,
            hasSchedule = hasSchedule,
            hasConfigField = hasConfigField,
            extendsClassVisitor = extendsClassVisitor,
            referencedOwners = owners,
        )
    }

    /** 审计重定位后的 JAR：零重复条目、零签名残留、零未重定位底座前缀。 */
    fun auditRelocatedJar(jarFile: File): List<String> {
        val violations = ArrayList<String>()
        val seenEntries = HashSet<String>()
        JarFile(jarFile).use { jf ->
            val entries = jf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                val name = e.name
                if (e.isDirectory) continue
                if (!seenEntries.add(name)) {
                    violations += "${jarFile.name} duplicate entry: $name"
                }
                val upper = name.uppercase(Locale.ROOT)
                if (name.startsWith("META-INF/") && (upper.endsWith(".SF") || upper.endsWith(".DSA") || upper.endsWith(".RSA"))) {
                    violations += "${jarFile.name} retained signature file: $name"
                }
                if (!name.endsWith(".class")) continue
                val mrPrefix = ModuleLoader.extractMultiReleasePrefix(name)
                val internalName = name.substring(mrPrefix.length, name.length - 6)
                for (forbidden in FORBIDDEN_UNRELOCATED_PREFIXES) {
                    if (internalName.startsWith(forbidden)) {
                        violations += "${jarFile.name} entry not relocated: $name"
                    }
                }
                if (internalName == "module-info") continue
                val bytes = jf.getInputStream(e).use { it.readBytes() }
                val summary = inspectClass(bytes)
                for (owner in summary.referencedOwners) {
                    for (forbidden in FORBIDDEN_UNRELOCATED_PREFIXES) {
                        if (owner.startsWith(forbidden)) {
                            violations += "${jarFile.name} :: $name references unrelocated owner $owner"
                        }
                    }
                }
            }
        }
        return violations
    }

    private fun recordOwner(out: MutableSet<String>, internalOrArray: String?) {
        if (internalOrArray.isNullOrEmpty()) return
        if (internalOrArray.startsWith("[")) {
            recordType(out, Type.getType(internalOrArray))
        } else {
            out += internalOrArray
        }
    }

    private fun recordDescriptor(out: MutableSet<String>, descriptor: String?) {
        if (descriptor.isNullOrEmpty()) return
        val t = Type.getType(descriptor)
        if (t.sort == Type.METHOD) {
            recordType(out, t.returnType)
            t.argumentTypes.forEach { recordType(out, it) }
        } else {
            recordType(out, t)
        }
    }

    private fun recordType(out: MutableSet<String>, type: Type?) {
        if (type == null) return
        when (type.sort) {
            Type.ARRAY -> recordType(out, type.elementType)
            Type.OBJECT -> out += type.internalName
        }
    }
}

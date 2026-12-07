package taboolib.verification.kit.live

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.Remapper
import org.tabooproject.reflex.index.ClassIndexWriter
import taboolib.loader.relocate.JarRelocator
import taboolib.loader.relocate.PackageRemapper
import taboolib.verification.kit.VerificationIndex
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/**
 * 将 Gradle 编译好的正规 Kotlin 探针源码集打包为严格遵循 6.5 规范的真实插件 JAR：
 * - 普通 Bukkit 插件：仅带重定位到 `<pluginPkg>.boot.*` 的极薄 boot + BukkitPlugin 壳 + 业务类（经 `PackageRemapper.forDeps()` 重定位）+ `META-INF/taboolib/index`；
 * - 轻插件：无 boot、无平台壳，仅带 `manifest.properties` + 重定位业务类 + `META-INF/taboolib/index`，放置于 `light-plugins/`；
 * - Application 探针：带重定位 boot + App 壳 + 纯 Java `Main` 入口，可直接 `java -cp ... Main` 启动真实进程。
 */
object ProbePackager {

    data class BukkitPluginSpec(
        val pluginId: String,
        val pluginPackage: String,
        val modules: List<String>,
        val apiVersion: String,
        val classAndResourceDirs: List<File>,
        val depends: List<String> = emptyList(),
        val softDepends: List<String> = emptyList(),
        val extraResources: Map<String, ByteArray> = emptyMap(),
    )

    data class LightPluginSpec(
        val pluginId: String,
        val pluginPackage: String,
        val modules: List<String>,
        val classAndResourceDirs: List<File>,
        val depends: List<String> = emptyList(),
        val softDepends: List<String> = emptyList(),
        val extraResources: Map<String, ByteArray> = emptyMap(),
    )

    data class AppProbeSpec(
        val pluginId: String,
        val pluginPackage: String,
        val modules: List<String>,
        val classAndResourceDirs: List<File>,
        val extraResources: Map<String, ByteArray> = emptyMap(),
    )

    fun packageBukkitPlugin(
        outJar: File,
        index: VerificationIndex,
        repoUrl: String,
        spec: BukkitPluginSpec,
    ): File {
        outJar.parentFile.mkdirs()
        val work = Files.createTempDirectory("tb-probe-bukkit-${spec.pluginId}-")
        try {
            val bootPkg = "${spec.pluginPackage}.boot"
            val relocShell = buildRelocatedShell(
                work = work,
                bootJar = index.requireModuleJar("boot"),
                platformJar = index.requireModuleJar("platform-bukkit-entry"),
                shellPrefix = "taboolib/platform/BukkitPlugin",
                targetBootPkg = bootPkg,
            )
            val relocBiz = buildRelocatedBusinessJar(work, spec.classAndResourceDirs)

            val seen = HashSet<String>()
            JarOutputStream(FileOutputStream(outJar)).use { jos ->
                val yml = buildString {
                    appendLine("name: ${spec.pluginId}")
                    appendLine("version: 1.0.0")
                    appendLine("main: $bootPkg.BukkitPlugin")
                    if (spec.apiVersion.isNotEmpty()) appendLine("api-version: '${spec.apiVersion}'")
                    if (spec.depends.isNotEmpty()) appendLine("depend: [${spec.depends.joinToString(", ")}]")
                    if (spec.softDepends.isNotEmpty()) appendLine("softdepend: [${spec.softDepends.joinToString(", ")}]")
                }
                writeEntry(jos, seen, "plugin.yml", yml.toByteArray(StandardCharsets.UTF_8))
                writeEntry(
                    jos, seen, "META-INF/taboolib/manifest.properties",
                    manifestContent(index.version, spec.pluginId, spec.pluginPackage, spec.modules),
                )
                writeEntry(jos, seen, "META-INF/taboolib/env.properties", envContent(repoUrl))
                for ((path, bytes) in spec.extraResources) {
                    writeEntry(jos, seen, path, bytes)
                }
                copyJarEntries(relocShell, jos, seen)
                copyJarEntries(relocBiz, jos, seen)
            }
            appendTabooLibIndex(outJar)
            return outJar
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    fun packageLightPlugin(
        outJar: File,
        index: VerificationIndex,
        spec: LightPluginSpec,
    ): File {
        outJar.parentFile.mkdirs()
        val work = Files.createTempDirectory("tb-probe-light-${spec.pluginId}-")
        try {
            val relocBiz = buildRelocatedBusinessJar(work, spec.classAndResourceDirs)
            val seen = HashSet<String>()
            JarOutputStream(FileOutputStream(outJar)).use { jos ->
                val manifest = buildString {
                    appendLine("runtime-mode=shared")
                    appendLine("series=6.5")
                    appendLine("version=${index.version}")
                    appendLine("kotlin=1.8.22")
                    appendLine("kotlin-coroutines=1.7.3")
                    appendLine("plugin-id=${spec.pluginId}")
                    appendLine("plugin-package=${spec.pluginPackage}")
                    appendLine("modules=${spec.modules.joinToString(",")}")
                    if (spec.depends.isNotEmpty()) appendLine("plugin-depends=${spec.depends.joinToString(",")}")
                    if (spec.softDepends.isNotEmpty()) appendLine("plugin-soft-depends=${spec.softDepends.joinToString(",")}")
                }
                writeEntry(jos, seen, "META-INF/taboolib/manifest.properties", manifest.toByteArray(StandardCharsets.UTF_8))
                for ((path, bytes) in spec.extraResources) {
                    writeEntry(jos, seen, path, bytes)
                }
                copyJarEntries(relocBiz, jos, seen)
            }
            appendTabooLibIndex(outJar)
            return outJar
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    /** 打包独立 Application 探针 JAR，返回 `(outJar, mainClassName)`。 */
    fun packageAppProbe(
        outJar: File,
        index: VerificationIndex,
        repoUrl: String,
        spec: AppProbeSpec,
    ): Pair<File, String> {
        outJar.parentFile.mkdirs()
        val work = Files.createTempDirectory("tb-probe-app-${spec.pluginId}-")
        try {
            val bootPkg = "${spec.pluginPackage}.boot"
            val bootSlash = bootPkg.replace('.', '/')
            val relocShell = buildRelocatedShell(
                work = work,
                bootJar = index.requireModuleJar("boot"),
                platformJar = index.requireModuleJar("platform-application-entry"),
                shellPrefix = "taboolib/platform/App",
                targetBootPkg = bootPkg,
            )
            val relocBiz = buildRelocatedBusinessJar(work, spec.classAndResourceDirs)
            val mainInternal = "$bootSlash/ProbeAppBootstrapMain"
            val mainBytes = generateAppBootstrapMain(mainInternal, "$bootSlash/App")

            val seen = HashSet<String>()
            JarOutputStream(FileOutputStream(outJar)).use { jos ->
                writeEntry(jos, seen, "$mainInternal.class", mainBytes)
                writeEntry(
                    jos, seen, "META-INF/taboolib/manifest.properties",
                    manifestContent(index.version, spec.pluginId, spec.pluginPackage, spec.modules),
                )
                writeEntry(jos, seen, "META-INF/taboolib/env.properties", envContent(repoUrl))
                for ((path, bytes) in spec.extraResources) {
                    writeEntry(jos, seen, path, bytes)
                }
                copyJarEntries(relocShell, jos, seen)
                copyJarEntries(relocBiz, jos, seen)
            }
            appendTabooLibIndex(outJar)
            return outJar to mainInternal.replace('/', '.')
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    /**
     * 生成零外部依赖的 Java 8 `main(String[])` 入口类：
     * 在独立的 `URLClassLoader` 中加载 `App` 壳（规避 JDK 9+ `BuiltinClassLoader` 忽略 `ClassLoader.parent` 的限制），
     * 依次调用 `App.init()` 与 `App.shutdown()`。
     */
    private fun generateAppBootstrapMain(mainInternal: String, appInternal: String): ByteArray {
        val appDot = appInternal.replace('/', '.')
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, mainInternal, null, "java/lang/Object", null)
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "main", "([Ljava/lang/String;)V", null, arrayOf("java/lang/Exception"))
        mv.visitCode()
        // URL[] urls = new URL[] { new File(args[0]).toURI().toURL() };
        mv.visitInsn(Opcodes.ICONST_1)
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/net/URL")
        mv.visitInsn(Opcodes.DUP)
        mv.visitInsn(Opcodes.ICONST_0)
        mv.visitTypeInsn(Opcodes.NEW, "java/io/File")
        mv.visitInsn(Opcodes.DUP)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitInsn(Opcodes.ICONST_0)
        mv.visitInsn(Opcodes.AALOAD)
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>", "(Ljava/lang/String;)V", false)
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/File", "toURI", "()Ljava/net/URI;", false)
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/net/URI", "toURL", "()Ljava/net/URL;", false)
        mv.visitInsn(Opcodes.AASTORE)
        // URLClassLoader cl = new URLClassLoader(urls, ClassLoader.getSystemClassLoader().getParent());
        mv.visitTypeInsn(Opcodes.NEW, "java/net/URLClassLoader")
        mv.visitInsn(Opcodes.DUP_X1)
        mv.visitInsn(Opcodes.SWAP)
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/ClassLoader", "getSystemClassLoader", "()Ljava/lang/ClassLoader;", false)
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/ClassLoader", "getParent", "()Ljava/lang/ClassLoader;", false)
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/net/URLClassLoader", "<init>", "([Ljava/net/URL;Ljava/lang/ClassLoader;)V", false)
        mv.visitVarInsn(Opcodes.ASTORE, 1)
        // Class<?> app = cl.loadClass(appDot);
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitLdcInsn(appDot)
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/ClassLoader", "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", false)
        mv.visitVarInsn(Opcodes.ASTORE, 2)
        // app.getMethod("init").invoke(null);
        mv.visitVarInsn(Opcodes.ALOAD, 2)
        mv.visitLdcInsn("init")
        mv.visitInsn(Opcodes.ICONST_0)
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class")
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getMethod", "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false)
        mv.visitInsn(Opcodes.ACONST_NULL)
        mv.visitInsn(Opcodes.ICONST_0)
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object")
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false)
        mv.visitInsn(Opcodes.POP)
        // app.getMethod("shutdown").invoke(null);
        mv.visitVarInsn(Opcodes.ALOAD, 2)
        mv.visitLdcInsn("shutdown")
        mv.visitInsn(Opcodes.ICONST_0)
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class")
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getMethod", "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false)
        mv.visitInsn(Opcodes.ACONST_NULL)
        mv.visitInsn(Opcodes.ICONST_0)
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object")
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false)
        mv.visitInsn(Opcodes.POP)
        // cl.close();
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/net/URLClassLoader", "close", "()V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun buildRelocatedShell(
        work: Path,
        bootJar: File,
        platformJar: File,
        shellPrefix: String,
        targetBootPkg: String,
    ): File {
        val rawShell = work.resolve("raw-shell.jar").toFile()
        val seen = HashSet<String>()
        JarOutputStream(FileOutputStream(rawShell)).use { jos ->
            copyJarEntries(bootJar, jos, seen)
            JarFile(platformJar).use { pjf ->
                val entries = pjf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory || !e.name.endsWith(".class")) continue
                    val internal = e.name.removeSuffix(".class")
                    val isShell = internal == shellPrefix ||
                        internal.startsWith("$shellPrefix$") ||
                        (shellPrefix == "taboolib/platform/App" && (internal == "taboolib/platform/AppEnv" || internal.startsWith("taboolib/platform/AppEnv$")))
                    if (isShell) {
                        writeEntry(jos, seen, e.name, pjf.getInputStream(e).use { it.readBytes() })
                    }
                }
            }
        }
        val bootSlash = targetBootPkg.replace('.', '/')
        val relocShell = work.resolve("reloc-shell.jar").toFile()
        JarRelocator.remapJar(rawShell, relocShell, object : Remapper() {
            override fun map(n: String): String {
                if (n.startsWith("taboolib/boot/")) return "$bootSlash/${n.removePrefix("taboolib/boot/")}"
                if (n == shellPrefix || n.startsWith("$shellPrefix$")) {
                    val simple = shellPrefix.substringAfterLast('/')
                    return "$bootSlash/$simple${n.removePrefix(shellPrefix)}"
                }
                if (shellPrefix == "taboolib/platform/App" && (n == "taboolib/platform/AppEnv" || n.startsWith("taboolib/platform/AppEnv$"))) {
                    return "$bootSlash/AppEnv${n.removePrefix("taboolib/platform/AppEnv")}"
                }
                return n
            }
        })
        return relocShell
    }

    private fun buildRelocatedBusinessJar(work: Path, dirs: List<File>): File {
        val rawBiz = work.resolve("raw-biz.jar").toFile()
        val seen = HashSet<String>()
        JarOutputStream(FileOutputStream(rawBiz)).use { jos ->
            for (dir in dirs) {
                if (!dir.isDirectory) continue
                val root = dir.toPath()
                Files.walk(root).use { stream ->
                    stream.filter { Files.isRegularFile(it) }.forEach { file ->
                        val rel = root.relativize(file).toString().replace('\\', '/')
                        writeEntry(jos, seen, rel, Files.readAllBytes(file))
                    }
                }
            }
        }
        val relocBiz = work.resolve("reloc-biz.jar").toFile()
        JarRelocator.remapJar(rawBiz, relocBiz, PackageRemapper.forDeps())
        return relocBiz
    }

    private fun manifestContent(version: String, pluginId: String, pluginPkg: String, modules: List<String>): ByteArray {
        return buildString {
            appendLine("runtime-mode=shared")
            appendLine("series=6.5")
            appendLine("version=$version")
            appendLine("kotlin=1.8.22")
            appendLine("kotlin-coroutines=1.7.3")
            appendLine("plugin-id=$pluginId")
            appendLine("plugin-package=$pluginPkg")
            appendLine("modules=${modules.joinToString(",")}")
        }.toByteArray(StandardCharsets.UTF_8)
    }

    private fun envContent(repoUrl: String): ByteArray {
        return buildString {
            appendLine("debug=false")
            appendLine("repo-central=$repoUrl")
            appendLine("repo-taboolib=$repoUrl")
            appendLine("disable-when-primitive-loader-error=true")
        }.toByteArray(StandardCharsets.UTF_8)
    }

    private fun appendTabooLibIndex(jarFile: File) {
        ClassIndexWriter.appendToJar(
            jarFile,
            "META-INF/taboolib/index",
            { entry ->
                if (!entry.hasMetadata()) return@appendToJar false
                val name = entry.className
                if (".boot." in name || name.startsWith("taboolib.boot.") || ".library." in name || ".libs." in name) {
                    return@appendToJar false
                }
                val suffix = name.substringAfterLast('$', "")
                if (suffix.isNotEmpty() && suffix.all { it.isDigit() }) return@appendToJar false
                true
            },
            setOf("taboolib.deps.kotlin."),
            setOf("taboolib.deps.kotlin.jvm.internal.", "taboolib.deps.kotlin.coroutines.jvm.internal."),
            { path -> path.startsWith("META-INF/taboolib/nms-proxy/") && path.endsWith(".bin") },
        )
    }

    private fun copyJarEntries(src: File, jos: JarOutputStream, seen: MutableSet<String>) {
        JarFile(src).use { jf ->
            val entries = jf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory || e.name == "META-INF/MANIFEST.MF" || !seen.add(e.name)) continue
                jos.putNextEntry(JarEntry(e.name))
                jf.getInputStream(e).use { it.copyTo(jos) }
                jos.closeEntry()
            }
        }
    }

    private fun writeEntry(jos: JarOutputStream, seen: MutableSet<String>, name: String, bytes: ByteArray) {
        if (!seen.add(name)) return
        jos.putNextEntry(JarEntry(name))
        jos.write(bytes)
        jos.closeEntry()
    }
}

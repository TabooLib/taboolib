package taboolib.verification.runtime

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import taboolib.boot.ClassLoaderBridge
import taboolib.loader.ModuleLoader
import taboolib.loader.RuntimeLoader
import taboolib.verification.kit.BytecodeAudit
import taboolib.verification.kit.LocalMavenServer
import taboolib.verification.kit.VerificationIndex
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/**
 * L2 门禁：全量真实产物重定位、ASM 零残留审计、跨池描述符链接校验与 100% 离线温启动。
 */
class RealArtifactRelocationSpec {

    private val index = VerificationIndex.load()

    @TempDir
    lateinit var tempDir: Path

    @AfterEach
    fun tearDown() {
        RuntimeLoader.resetForTesting()
    }

    private class ChildFirstPluginClassLoader(urls: Array<URL>, parent: ClassLoader) : URLClassLoader(urls, parent) {
        @Suppress("unused")
        private var libraryLoader: ClassLoader? = null

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            synchronized(getClassLoadingLock(name)) {
                findLoadedClass(name)?.let { return it }
                if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("sun.") || name.startsWith("jdk.")) {
                    return super.loadClass(name, resolve)
                }
                runCatching { findClass(name) }.getOrNull()?.let { c ->
                    if (resolve) resolveClass(c)
                    return c
                }
                libraryLoader?.let { lib ->
                    runCatching { lib.loadClass(name) }.getOrNull()?.let { c ->
                        if (resolve) resolveClass(c)
                        return c
                    }
                }
                return super.loadClass(name, resolve)
            }
        }
    }

    @Test
    fun `full standard bundle relocates with zero residue links cleanly and warm-starts offline`() {
        val repo = LocalMavenServer(index)
        val pluginsDir = tempDir.resolve("plugins").toFile().apply { mkdirs() }
        val libsDir = tempDir.resolve("libraries").toFile()
        val cacheDir = tempDir.resolve("cache/taboolib").toFile()

        val bukkitSuite = index.moduleJars.keys.filterNot { mod ->
            mod == "boot" || mod.startsWith("database") || mod.startsWith("script-") ||
                mod == "minecraft-kether" || mod == "incision" ||
                (mod.startsWith("platform-") && mod != "platform-bukkit" && mod != "platform-bukkit-xseries")
        }
        val pluginJar = buildBootOnlyPluginJar(
            out = File(pluginsDir, "RealProbe.jar"),
            entryClassName = "com.verify.realprobe.boot.Entry",
            manifest = """
                runtime-mode=shared
                series=6.5
                version=${index.version}
                kotlin=1.8.22
                kotlin-coroutines=1.7.3
                plugin-id=RealProbe
                plugin-package=com.verify.realprobe
                modules=${bukkitSuite.joinToString(",")}
            """.trimIndent() + "\n",
        )

        val overrides = linkedMapOf(
            "repo-central" to repo.url,
            "repo-taboolib" to repo.url,
            "file-libs" to libsDir.absolutePath,
            "cache-dir" to cacheDir.absolutePath,
        )

        URLClassLoader(index.serverApiUrls.toTypedArray(), ClassLoader.getSystemClassLoader().parent).use { serverParent ->
            try {
                // Phase A: 冷启动
                ChildFirstPluginClassLoader(arrayOf(pluginJar.toURI().toURL()), serverParent).use { pluginCl ->
                    val handle = launch(pluginCl, pluginJar, serverParent, overrides)
                    assertNotNull(handle)

                    // Phase B: ASM 零残留审计
                    val depCached = File(cacheDir, "deps").listFiles { _, n -> n.endsWith(".jar") } ?: emptyArray()
                    val coreCached = File(cacheDir, "core/6.5").listFiles { _, n -> n.endsWith(".jar") } ?: emptyArray()
                    assertEquals(7, depCached.size, "Expected 7 bootstrap dep JARs, got ${depCached.size}")
                    assertTrue(coreCached.size >= 30, "Expected >=30 relocated core+standard+bukkit JARs, got ${coreCached.size}")

                    val violations = (depCached + coreCached).flatMap { BytecodeAudit.auditRelocatedJar(it) }
                    assertTrue(violations.isEmpty()) {
                        "Relocated JAR ASM zero-residue audit failed (${violations.size} issues):\n${violations.take(40).joinToString("\n")}"
                    }

                    // Phase C: 逐模块代表类描述符链接校验
                    for (clsName in REPRESENTATIVE_CLASSES) {
                        val loaded = Class.forName(clsName, false, pluginCl)
                        assertNotNull(loaded, "Failed to load $clsName")
                        loaded.declaredMethods
                        loaded.declaredFields
                    }

                    (handle as AutoCloseable).close()
                }

                // Phase D: 关闭 HTTP 仓库后验证 100% 离线温启动
                repo.close()
                System.getProperties().remove("taboolib.shared.registry")
                ClassLoaderBridge.sharedMap("loaders").clear()
                ClassLoaderBridge.sharedMap("locks").clear()
                RuntimeLoader.resetForTesting()

                ChildFirstPluginClassLoader(arrayOf(pluginJar.toURI().toURL()), serverParent).use { warmCl ->
                    val warmHandle = launch(warmCl, pluginJar, serverParent, overrides)
                    assertNotNull(warmHandle)
                    assertNotNull(Class.forName("taboolib.module.ui.MenuHolder", false, warmCl))
                    assertNotNull(Class.forName("taboolib.module.configuration.Configuration", false, warmCl))
                    (warmHandle as AutoCloseable).close()
                }
            } finally {
                repo.close()
            }
        }
    }

    private fun launch(cl: ClassLoader, pluginJar: File, serverParent: ClassLoader, overrides: Map<String, String>): Any {
        val entry = cl.loadClass("com.verify.realprobe.boot.Entry")
        val launcher = cl.loadClass("taboolib.boot.Launcher")
        return launcher.getMethod("launch", Class::class.java, File::class.java, ClassLoader::class.java, String::class.java, Map::class.java)
            .invoke(null, entry, pluginJar, serverParent, "RealProbe", overrides)
    }

    private fun buildBootOnlyPluginJar(out: File, entryClassName: String, manifest: String): File {
        val bootJar = index.requireModuleJar("boot")
        val entryInternal = entryClassName.replace('.', '/')
        val cw = ClassWriter(0).apply {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, entryInternal, null, "java/lang/Object", null)
            visitEnd()
        }
        JarOutputStream(FileOutputStream(out)).use { jos ->
            JarFile(bootJar).use { boot ->
                val entries = boot.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory || !e.name.endsWith(".class")) continue
                    jos.putNextEntry(JarEntry(e.name))
                    boot.getInputStream(e).use { it.copyTo(jos) }
                    jos.closeEntry()
                }
            }
            jos.putNextEntry(JarEntry("$entryInternal.class"))
            jos.write(cw.toByteArray())
            jos.closeEntry()

            jos.putNextEntry(JarEntry("${ModuleLoader.META_INF_DIR}manifest.properties"))
            jos.write(manifest.toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
        }
        return out
    }

    companion object {
        private val REPRESENTATIVE_CLASSES = listOf(
            "taboolib.deps.kotlin.Unit",
            "taboolib.deps.kotlin.LazyKt",
            "taboolib.deps.kotlinx.coroutines.Dispatchers",
            "taboolib.deps.org.tabooproject.reflex.Reflex",
            "taboolib.deps.org.tabooproject.reflex.ClassAnalyser",
            "taboolib.common.TabooLib",
            "taboolib.common.runtime.PluginContext",
            "taboolib.common.runtime.ScopedContext",
            "taboolib.common.runtime.platform.PlatformProvider",
            "taboolib.common.platform.PlatformFactory",
            "taboolib.common.inject.ClassVisitorHandler",
            "taboolib.common.io.ProjectScannerKt",
            "taboolib.module.configuration.Configuration",
            "taboolib.expansion.ChainKt",
            "taboolib.module.chat.Components",
            "taboolib.module.lang.Language",
            "taboolib.module.metrics.Metrics",
            "taboolib.module.effect.ParticleObj",
            "taboolib.module.porticus.Porticus",
            "taboolib.platform.BukkitRuntime",
            "taboolib.platform.IllegalAccess",
            "taboolib.platform.util.BukkitPluginKt",
            "taboolib.module.ui.MenuHolder",
            "taboolib.module.ui.ClickListener",
            "taboolib.module.nms.MinecraftVersion",
            "taboolib.module.nms.MeteorReflection",
            "taboolib.library.xseries.XMaterial",
        )
    }
}

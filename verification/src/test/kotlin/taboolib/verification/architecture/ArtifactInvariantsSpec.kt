package taboolib.verification.architecture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.tabooproject.reflex.index.ClassIndex
import taboolib.loader.ModuleLoader
import taboolib.verification.kit.BytecodeAudit
import taboolib.verification.kit.VerificationIndex
import java.io.File
import java.io.FileInputStream
import java.util.Properties
import java.util.jar.JarFile

/**
 * L1 全仓构建产物不变量门禁（复用同一份 [VerificationIndex]）：
 * 1. `:common:boot` 体积上限（50 KB）、Java 8 字节码与零外部/零共享核依赖；
 * 2. `:common:common-core` 排除 `Launcher`、保留必需桥接类、禁用 Removal API；
 * 3. 五大平台入口壳零 `<clinit>`、零核心符号泄漏，桥接类零 Kotlin 符号；
 * 4. 引导版本与 `gradle.properties` 一致、无废弃 `boot.properties`/`module.properties`；
 * 5. 全仓共享模块 `@Inject`/`@Awake`/`@SubscribeEvent`/`@Schedule`/`@Config`/`ClassVisitor` 完整进入编译期索引。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ArtifactInvariantsSpec {

    private val index = VerificationIndex.load()

    @Test
    fun `boot jar stays within 50KB budget with Java 8 bytecode and zero external or core refs`() {
        val bootJar = index.requireModuleJar("boot")
        assertTrue(bootJar.length() <= BOOT_JAR_BUDGET_BYTES) {
            ":common:boot jar exceeded 50 KB budget: ${bootJar.length()} bytes"
        }
        val violations = ArrayList<String>()
        JarFile(bootJar).use { jf ->
            val entries = jf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory || !e.name.endsWith(".class")) continue
                val summary = BytecodeAudit.inspectClass(jf.getInputStream(e).use { it.readBytes() })
                if (summary.majorVersion > BytecodeAudit.JAVA_8_MAJOR) {
                    violations += "${e.name} bytecode major=${summary.majorVersion} > 52 (Java 8)"
                }
                for (ref in summary.referencedOwners) {
                    val allowed = ref.startsWith("java/") ||
                        ref.startsWith("javax/") ||
                        ref.startsWith("org/w3c/dom/") ||
                        ref == "sun/misc/Unsafe" ||
                        ref.startsWith("taboolib/boot/")
                    if (!allowed) {
                        violations += "${e.name} references forbidden external/core owner: $ref"
                    }
                }
            }
        }
        assertTrue(violations.isEmpty()) { ":common:boot purity violations:\n${violations.joinToString("\n")}" }
    }

    @Test
    fun `Reflex compile API exposes framework package without adding a runtime module`() {
        JarFile(index.requireModuleJar("common-reflex")).use { jar ->
            assertNotNull(jar.getEntry("taboolib/library/reflex/ReflexClass.class"))
            assertNotNull(jar.getEntry("taboolib/library/reflex/index/ClassIndex.class"))
            assertFalse(jar.entries().asSequence().any { it.name.startsWith("kotlin/") || it.name.startsWith("org/objectweb/asm/") })
        }
        assertFalse("common-reflex" in ModuleLoader.CORE_MODULES)
    }

    @Test
    fun `common-core jar honors contract and avoids removal APIs`() {
        val coreJar = index.requireModuleJar("common-core")
        val violations = ArrayList<String>()
        val bootBundled = HashSet<String>()
        var implVersion: String?

        JarFile(coreJar).use { jf ->
            implVersion = jf.manifest?.mainAttributes?.getValue("Implementation-Version")
            val entries = jf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                val name = e.name
                if (name == "META-INF/taboolib/boot.properties") {
                    violations += "common-core shadowJar must not bundle removed boot.properties"
                }
                if (name.startsWith("taboolib/boot/Launcher") && name.endsWith(".class")) {
                    violations += "common-core shadowJar must exclude Launcher: $name"
                }
                if (name.startsWith("taboolib/boot/") && name.endsWith(".class")) {
                    bootBundled += name
                }
                if (!e.isDirectory && name.endsWith(".class")) {
                    val summary = BytecodeAudit.inspectClass(jf.getInputStream(e).use { it.readBytes() })
                    if (summary.majorVersion > BytecodeAudit.JAVA_8_MAJOR) {
                        violations += "$name bytecode major=${summary.majorVersion} > 52"
                    }
                    for (ref in summary.referencedOwners) {
                        if (ref == "java/security/AccessController" ||
                            ref == "java/lang/SecurityManager" ||
                            ref.startsWith("java/security/Privileged")
                        ) {
                            violations += "$name directly links deprecated-for-removal API: $ref"
                        }
                    }
                }
            }
        }

        assertNotNull(implVersion, "common-core MANIFEST.MF missing Implementation-Version")
        assertFalse(implVersion!!.trim().isEmpty(), "common-core Implementation-Version must not be blank")
        for (required in REQUIRED_BOOT_CLASSES) {
            assertTrue(required in bootBundled, "common-core missing required boot class: $required")
        }
        assertTrue(violations.isEmpty()) { "common-core contract violations:\n${violations.joinToString("\n")}" }
    }

    @Test
    fun `all five platform entry shells have zero clinit and zero core or kotlin symbol leaks`() {
        val violations = ArrayList<String>()
        for ((module, shellInternal) in PLATFORM_SHELLS) {
            val bridgeInternal = "$shellInternal\$Bridge"
            JarFile(index.requireModuleJar(module)).use { runtime ->
                assertFalse(runtime.entries().asSequence().any { it.name == "$shellInternal.class" || it.name.startsWith("$shellInternal\$") })
            }
            val jar = index.requireModuleJar("$module-entry")
            JarFile(jar).use { jf ->
                val shellEntry = jf.getJarEntry("$shellInternal.class")
                val bridgeEntry = jf.getJarEntry("$bridgeInternal.class")
                assertNotNull(shellEntry, "$module missing shell class $shellInternal")
                assertNotNull(bridgeEntry, "$module missing Bridge class $bridgeInternal")

                val shell = BytecodeAudit.inspectClass(jf.getInputStream(shellEntry).use { it.readBytes() })
                if (shell.majorVersion > BytecodeAudit.JAVA_8_MAJOR) {
                    violations += "$shellInternal bytecode major=${shell.majorVersion} > 52"
                }
                if (shell.hasClinit) {
                    violations += "$shellInternal must NOT have a static initializer (<clinit>)"
                }
                for (ref in shell.referencedOwners) {
                    if (SHELL_FORBIDDEN_PREFIXES.any { ref.startsWith(it) }) {
                        violations += "$shellInternal leaks forbidden CorePool/Kotlin symbol: $ref"
                    }
                }

                val bridge = BytecodeAudit.inspectClass(jf.getInputStream(bridgeEntry).use { it.readBytes() })
                if (bridge.majorVersion > BytecodeAudit.JAVA_8_MAJOR) {
                    violations += "$bridgeInternal bytecode major=${bridge.majorVersion} > 52"
                }
                for (ref in bridge.referencedOwners) {
                    if (BRIDGE_FORBIDDEN_PREFIXES.any { ref.startsWith(it) }) {
                        violations += "$bridgeInternal must remain pure Java without Kotlin/Reflex symbol: $ref"
                    }
                }
            }
        }
        assertTrue(violations.isEmpty()) { "Platform entry shell isolation violations:\n${violations.joinToString("\n")}" }
    }

    @Test
    fun `bootstrap dependency versions match gradle properties and no stale metadata remains`() {
        val gradleProps = Properties().apply {
            FileInputStream(File(index.rootDir, "gradle.properties")).use { load(it) }
        }
        assertEquals(gradleProps.getProperty("reflexVersion"), ModuleLoader.REFLEX_VERSION, "ModuleLoader.REFLEX_VERSION drift")
        assertEquals(gradleProps.getProperty("asmVersion"), ModuleLoader.ASM_VERSION, "ModuleLoader.ASM_VERSION drift")
        for (core in ModuleLoader.CORE_MODULES) {
            assertTrue(core in index.moduleJars, "CORE_MODULES references unknown module: $core")
        }

        val violations = ArrayList<String>()
        for ((mod, jar) in index.moduleJars) {
            JarFile(jar).use { jf ->
                if (jf.getJarEntry("META-INF/taboolib/boot.properties") != null) {
                    violations += "$mod still contains removed META-INF/taboolib/boot.properties"
                }
                if (jf.getJarEntry("META-INF/taboolib/module.properties") != null) {
                    violations += "$mod still contains removed META-INF/taboolib/module.properties"
                }
            }
        }
        assertTrue(violations.isEmpty()) { "Stale metadata violations:\n${violations.joinToString("\n")}" }
    }

    @Test
    fun `all shared framework lifecycle and visitor classes are present in compile-time index`() {
        val violations = ArrayList<String>()
        for ((mod, jar) in index.moduleJars) {
            if (mod == "boot" || mod == "common-reflex" || mod.endsWith("-entry")) continue
            val modIndex = if (mod == "common-core") {
                null
            } else {
                ClassIndex.readFromJar(jar, "META-INF/taboolib/index", 21).also {
                    if (it == null) violations += "$mod is missing compile-time META-INF/taboolib/index"
                }
            }

            JarFile(jar).use { jf ->
                val entries = jf.entries()
                while (entries.hasMoreElements()) {
                    val je = entries.nextElement()
                    val name = je.name
                    if (je.isDirectory || !name.endsWith(".class") || name.startsWith("META-INF/")) continue
                    val internal = name.removeSuffix(".class")
                    if (!internal.startsWith("taboolib/") || internal in INDEX_ALLOWLIST) continue

                    val summary = BytecodeAudit.inspectClass(jf.getInputStream(je).use { it.readBytes() })
                    val dotName = internal.replace('/', '.')
                    if (summary.hasInject && modIndex != null && dotName !in modIndex) {
                        violations += "$mod -> @Inject class missing from ClassIndex: $dotName"
                    }
                    if (summary.isAbstractOrInterface) continue

                    val triggers = buildList {
                        if (summary.hasAwake) add("@Awake")
                        if (summary.hasSubscribeEvent) add("@SubscribeEvent")
                        if (summary.hasSchedule) add("@Schedule")
                        if (summary.hasConfigField) add("@Config")
                        if (summary.extendsClassVisitor) add("extends ClassVisitor")
                    }
                    if (triggers.isNotEmpty() && modIndex != null && dotName !in modIndex) {
                        violations += "$mod -> $internal missing from index: $triggers"
                    }
                }
            }
        }
        assertTrue(violations.isEmpty()) {
            "Compile-time ClassIndex violations in module shadowJars:\n${violations.joinToString("\n")}"
        }
    }

    companion object {
        private const val BOOT_JAR_BUDGET_BYTES = 50L * 1024L

        private val REQUIRED_BOOT_CLASSES = listOf(
            "taboolib/boot/ClassLoaderBridge.class",
            "taboolib/boot/ClassLoaderRegistry.class",
            "taboolib/boot/ClassLoaderRouter.class",
            "taboolib/boot/Environment.class",
            "taboolib/boot/MavenRepository.class",
            "taboolib/boot/PluginManifest.class",
        )

        private val PLATFORM_SHELLS = linkedMapOf(
            "platform-bukkit" to "taboolib/platform/BukkitPlugin",
            "platform-bungee" to "taboolib/platform/BungeePlugin",
            "platform-velocity" to "taboolib/platform/VelocityPlugin",
            "platform-afybroker" to "taboolib/platform/AfyBrokerPlugin",
            "platform-application" to "taboolib/platform/App",
        )

        private val SHELL_FORBIDDEN_PREFIXES = listOf(
            "taboolib/common/",
            "taboolib/loader/",
            "taboolib/deps/",
            "kotlin/",
            "kotlinx/",
            "org/tabooproject/",
            "taboolib/library/",
        )

        private val BRIDGE_FORBIDDEN_PREFIXES = listOf("kotlin/", "kotlinx/", "org/tabooproject/")

        private val INDEX_ALLOWLIST = setOf(
            "taboolib/common/inject/ClassVisitor",
            "taboolib/common/platform/ClassVisitorAwake",
            "taboolib/common/platform/event/EventBus",
            "taboolib/platform/AfyBrokerRuntime",
            "taboolib/platform/BungeeRuntime",
            "taboolib/platform/BukkitRuntime",
            "taboolib/platform/VelocityRuntime",
            "taboolib/platform/AppRuntime",
        )
    }
}

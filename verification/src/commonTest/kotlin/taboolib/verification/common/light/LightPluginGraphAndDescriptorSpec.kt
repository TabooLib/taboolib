package taboolib.verification.common.light

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import taboolib.common.LifeCycle
import taboolib.common.light.LightPluginContainer
import taboolib.common.light.LightPluginDescriptor
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.platform.PlatformProvider
import taboolib.common.runtime.platform.PlatformSession
import taboolib.verification.common.CommonSandbox
import taboolib.verification.common.WithCommonSandbox
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

@WithCommonSandbox
class LightPluginGraphAndDescriptorSpec {

    private fun writeLightJar(
        sandbox: CommonSandbox,
        targetDir: File,
        id: String,
        depends: List<String> = emptyList(),
        softDepends: List<String> = emptyList(),
    ): File {
        val built = sandbox.createPlugin(id, withIndex = true) {
            val manifest = buildString {
                appendLine("runtime-mode=shared")
                appendLine("series=6.5")
                appendLine("plugin-id=$id")
                appendLine("plugin-version=1.0.0")
                appendLine("plugin-package=com.demo.${id.replace('-', '_')}")
                if (depends.isNotEmpty()) appendLine("plugin-depends=${depends.joinToString(",")}")
                if (softDepends.isNotEmpty()) appendLine("plugin-soft-depends=${softDepends.joinToString(",")}")
            }
            addRawEntry("META-INF/taboolib/manifest.properties", manifest.toByteArray(StandardCharsets.UTF_8))
        }
        val dest = File(targetDir, "$id.jar")
        built.jarFile.copyTo(dest, overwrite = true)
        return dest
    }

    @Test
    fun `LightPluginDescriptor reads manifest metadata and dependencies accurately`(sandbox: CommonSandbox) {
        val plugin = sandbox.createPlugin("shop-addon", withIndex = false) {
            addRawEntry(
                "META-INF/taboolib/manifest.properties",
                """
                runtime-mode=shared
                series=6.5
                plugin-id=shop-addon
                plugin-version=2.3.1
                plugin-package=com.demo.shop
                plugin-depends=economy-core
                plugin-soft-depends=placeholders
                modules=platform-bukkit,basic-configuration
                """.trimIndent().toByteArray(StandardCharsets.UTF_8),
            )
        }

        val desc = LightPluginDescriptor.read(plugin.jarFile)
        assertEquals("shop-addon", desc.id)
        assertEquals("2.3.1", desc.version)
        assertEquals("com.demo.shop", desc.mainPackage)
        assertEquals(listOf("economy-core"), desc.depends)
        assertEquals(listOf("placeholders"), desc.softDepends)
        assertEquals(setOf("platform-bukkit", "basic-configuration"), desc.requiredModules)
    }

    @Test
    fun `LightPluginDescriptor rejects non-shared runtime mode`(sandbox: CommonSandbox) {
        val plugin = sandbox.createPlugin("isolated-addon", withIndex = false) {
            addRawEntry(
                "META-INF/taboolib/manifest.properties",
                "runtime-mode=isolated\nplugin-id=isolated-addon\n".toByteArray(StandardCharsets.UTF_8),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LightPluginDescriptor.read(plugin.jarFile)
        }
    }

    @Test
    fun `LightPluginContainer loadAll sorts diamond DAG, rejects missing hard depend and cycles, and blocks unsafe unload`(sandbox: CommonSandbox) {
        val host = sandbox.createPlugin("light-host")
        val stubProvider = object : PlatformProvider {
            override fun platformId(): String = "test"
            override fun open(context: PluginContext): PlatformSession = object : PlatformSession {
                override fun getContext(): PluginContext = context
                override fun lifeCycle(stage: LifeCycle) {}
                override fun close() { context.close() }
            }
        }
        host.ctx.put(PlatformProvider.CONTEXT_KEY, stubProvider)
        val dir = Files.createTempDirectory("tb-light-dag-").toFile()
        try {
            writeLightJar(sandbox, dir, "shop", depends = listOf("eco", "items"))
            writeLightJar(sandbox, dir, "items", depends = listOf("core"))
            writeLightJar(sandbox, dir, "eco", depends = listOf("core"))
            writeLightJar(sandbox, dir, "core")
            writeLightJar(sandbox, dir, "orphan", depends = listOf("nonexistent"))
            writeLightJar(sandbox, dir, "cyc-a", depends = listOf("cyc-b"))
            writeLightJar(sandbox, dir, "cyc-b", depends = listOf("cyc-a"))

            val container = LightPluginContainer(host.ctx, dir)
            try {
                val results = container.loadAll()
                val loadedIds = container.list().map { it.id }

                // 合法菱形 DAG 必须完整加载且满足拓扑序，不被循环/缺失依赖插件拖垮
                assertEquals(setOf("core", "eco", "items", "shop"), loadedIds.toSet())
                assertTrue(loadedIds.indexOf("core") < loadedIds.indexOf("eco"))
                assertTrue(loadedIds.indexOf("core") < loadedIds.indexOf("items"))
                assertTrue(loadedIds.indexOf("eco") < loadedIds.indexOf("shop"))
                assertTrue(loadedIds.indexOf("items") < loadedIds.indexOf("shop"))

                val failedIds = results.filterNot { it.success }.map { it.id }.toSet()
                assertTrue("orphan" in failedIds, "Missing hard dependency must fail: $results")
                assertTrue("cyc-a" in failedIds && "cyc-b" in failedIds, "Cyclic dependencies must fail: $results")

                // 存在下游硬依赖时卸载 core 必须被拒绝
                assertFalse(container.unload("core").success, "Unloading core with active dependents must fail")
            } finally {
                container.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}

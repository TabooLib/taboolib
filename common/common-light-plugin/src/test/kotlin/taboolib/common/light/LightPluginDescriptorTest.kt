package taboolib.common.light

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LightPluginDescriptorTest {

    @TempDir
    lateinit var tempDir: File

    private val platform = FakePlatform()

    @Test
    fun `bare jar falls back to file name and defaults`() {
        val descriptor = LightPluginDescriptor.read(writeJar(File(tempDir, "my-plugin.jar")), platform)

        assertEquals(LightPluginDescriptor(id = "my-plugin"), descriptor)
        assertEquals("1.0.0", descriptor.version)
    }

    @Test
    fun `manifest supplies id package and modules`() {
        val jar = writeJar(
            File(tempDir, "x.jar"),
            mapOf(MANIFEST_ENTRY to "runtime-mode=shared\nplugin-id=core-addon\nplugin-package=com.example.addon.\nmodules= basic-configuration, , bukkit-nms ,basic-configuration\n"),
        )
        val descriptor = LightPluginDescriptor.read(jar, platform)

        assertEquals("core-addon", descriptor.id)
        assertEquals("com.example.addon", descriptor.mainPackage)
        assertEquals(listOf("basic-configuration", "bukkit-nms"), descriptor.requiredModules.toList())
    }

    @Test
    fun `platform descriptor wins over manifest and package is derived from main class`() {
        val jar = writeJar(
            File(tempDir, "shop.jar"),
            mapOf(
                MANIFEST_ENTRY to "plugin-id=from-manifest\n",
                FakePlatform.DESCRIPTOR_ENTRY to "name=from-platform\nversion= 2.1.0 \nmain=com.example.shop.boot.ShopPlugin\ndescription=A shop\n",
            ),
        )

        val descriptor = LightPluginDescriptor.read(jar, platform)
        assertEquals("from-platform", descriptor.id)
        assertEquals("2.1.0", descriptor.version)
        assertEquals("com.example.shop", descriptor.mainPackage)
        assertEquals("A shop", descriptor.description)
        // 没有平台实现时只能看到 manifest
        assertEquals("from-manifest", LightPluginDescriptor.read(jar, null).id)
    }

    @Test
    fun `manifest package wins over main class and non boot main keeps its package`() {
        val withManifest = writeJar(
            File(tempDir, "a.jar"),
            mapOf(MANIFEST_ENTRY to "plugin-package=com.declared\n", FakePlatform.DESCRIPTOR_ENTRY to "name=a\nmain=com.example.boot.Main\n"),
        )
        val plainMain = writeJar(File(tempDir, "b.jar"), mapOf(FakePlatform.DESCRIPTOR_ENTRY to "name=b\nmain=com.example.Main\n"))
        val defaultPackageMain = writeJar(File(tempDir, "c.jar"), mapOf(FakePlatform.DESCRIPTOR_ENTRY to "name=c\nmain=Main\n"))

        assertEquals("com.declared", LightPluginDescriptor.read(withManifest, platform).mainPackage)
        assertEquals("com.example", LightPluginDescriptor.read(plainMain, platform).mainPackage)
        assertNull(LightPluginDescriptor.read(defaultPackageMain, platform).mainPackage)
    }

    @Test
    fun `dependency lists are trimmed deduplicated and exclude self and hard dependencies`() {
        val jar = writeJar(
            File(tempDir, "shop.jar"),
            mapOf(FakePlatform.DESCRIPTOR_ENTRY to "name=shop\ndepend=eco, eco ,SHOP,,lib\nsoftdepend=ECO,papi, papi,Shop\n"),
        )
        val descriptor = LightPluginDescriptor.read(jar, platform)

        assertEquals(listOf("eco", "lib"), descriptor.depends)
        assertEquals(listOf("papi"), descriptor.softDepends)
    }

    @Test
    fun `only shared runtime mode is accepted`() {
        val legacy = writeJar(File(tempDir, "old.jar"), mapOf(MANIFEST_ENTRY to "runtime-mode=legacy\n"))
        val shared = writeJar(File(tempDir, "new.jar"), mapOf(MANIFEST_ENTRY to "runtime-mode= SHARED \n"))

        val ex = assertThrows(IllegalArgumentException::class.java) { LightPluginDescriptor.read(legacy, platform) }
        assertTrue(ex.message!!.contains("runtime-mode=legacy"), ex.message)
        assertEquals("new", LightPluginDescriptor.read(shared, platform).id)
    }

    @Test
    fun `invalid ids and missing jars are rejected`() {
        for (badId in listOf("bad id", "..", "中文")) {
            val jar = writeJar(File(tempDir, "bad.jar"), mapOf(FakePlatform.DESCRIPTOR_ENTRY to "name=$badId\n"))
            val ex = assertThrows(IllegalArgumentException::class.java) { LightPluginDescriptor.read(jar, platform) }
            assertTrue(ex.message!!.startsWith("Invalid light plugin id"), ex.message)
        }
        assertThrows(IllegalArgumentException::class.java) { LightPluginDescriptor.read(File(tempDir, "none.jar"), platform) }
    }
}

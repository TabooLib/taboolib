package taboolib.common.io

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.tabooproject.reflex.ReflexClass
import taboolib.common.BinaryCache
import taboolib.common.runtime.PluginContext
import java.io.FileOutputStream
import java.lang.ref.SoftReference
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class ProjectScannerClassNamesTest {

    @Test
    fun `getRunningClassNames scans zip entries without asm or binary cache`(@TempDir tempDir: Path) {
        val jarFile = tempDir.resolve("class-names-${System.nanoTime()}.jar").toFile()
        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            listOf(
                "com/example/TopLevel.class",
                "com/example/TopLevel\$Inner.class",
                "com/example/TopLevel\$1.class",
                "com/example/TopLevel\$\$Lambda\$1.class",
                "module-info.class",
                "META-INF/Foo.class",
                "plugin.yml",
            ).forEach { name ->
                jos.putNextEntry(JarEntry(name))
                jos.write(byteArrayOf(0x00, 0x01))
                jos.closeEntry()
            }
        }

        val cacheName = "${jarFile.nameWithoutExtension}-${jarFile.absolutePath.digest().take(8)}"
        val cacheFile = BinaryCache.getCacheFile().resolve("binary/$cacheName.cache").apply { delete() }

        val ctx = PluginContext(Any(), "demo-class-names", javaClass.classLoader).jarFile(jarFile)
        val names = getRunningClassNames(ctx)

        assertEquals(
            setOf(
                "com.example.TopLevel",
                "com.example.TopLevel\$Inner",
                "com.example.TopLevel\$1",
                "com.example.TopLevel\$\$Lambda\$1",
            ),
            names
        )
        assertSame(names, getRunningClassNames(ctx))
        assertNull(ctx.get(PluginScanner.CLASS_MAP_KEY))
        assertFalse(cacheFile.exists())
    }

    @Test
    fun `getRunningClassNames reuses cached runningClassMapInJar keys`(@TempDir tempDir: Path) {
        val dummyJar = tempDir.resolve("cached-${System.nanoTime()}.jar").toFile().apply { writeText("not-a-zip") }
        val ctx = PluginContext(Any(), "demo-reuse", javaClass.classLoader).jarFile(dummyJar)
        ctx.put(
            PluginScanner.CLASS_MAP_KEY,
            SoftReference(mapOf("com.example.Cached" to ReflexClass.of(String::class.java)))
        )

        assertEquals(setOf("com.example.Cached"), getRunningClassNames(ctx))
    }
}

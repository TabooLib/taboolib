package taboolib.module.configuration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.module.configuration.util.expandVariants
import java.io.File
import java.nio.file.Path

/**
 * 验证 `Configuration.loadFromFiles` 与 `Configuration.loadFromFolder` 的并发解析、顺序保真、目录剪枝与异常传播策略。
 */
class ConfigurationBatchLoadTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun loadFromFilesPreservesInputOrderAndRunsOnLoaded() {
        val root = tempDir.resolve("ordered").toFile().apply { mkdirs() }
        val files = (1..24).map { idx ->
            File(root, "entry_%02d.yml".format(idx)).apply {
                writeText(
                    """
                    entry_$idx:
                      value: $idx
                      ${'$'}variants:
                        "{id}_plus":
                          value: ${idx + 100}
                    """.trimIndent()
                )
            }
        }

        val loaded = Configuration.loadFromFiles(
            files = files,
            onLoaded = { _, conf -> conf.expandVariants() },
        )

        assertEquals(files, loaded.keys.toList())
        for (idx in 1..24) {
            val conf = loaded.getValue(files[idx - 1])
            assertEquals(idx, conf.getInt("entry_$idx.value"))
            assertEquals(idx + 100, conf.getInt("entry_${idx}_plus.value"))
        }
    }

    @Test
    fun loadFromFolderSupportsDirectoryPruningAndMatchesSerialTraversalOrder() {
        val root = tempDir.resolve("tree").toFile().apply { mkdirs() }
        val activeDir = File(root, "active/sub").apply { mkdirs() }
        val skippedDir = File(root, "~disabled/nested").apply { mkdirs() }
        val f1 = File(root, "root.yml").apply { writeText("k: 1\n") }
        val f2 = File(activeDir, "leaf.yml").apply { writeText("k: 2\n") }
        val skipped = File(skippedDir, "ignored.yml").apply { writeText("k: 3\n") }
        File(activeDir, "note.txt").writeText("ignored non-yaml")

        val expectedOrder = arrayListOf<File>()
        fun walk(current: File) {
            if (current.isDirectory) {
                if (current.name.startsWith("~")) return
                current.listFiles()?.forEach { walk(it) }
            } else if (current.extension == "yml") {
                expectedOrder += current
            }
        }
        walk(root)

        val loaded = Configuration.loadFromFolder(
            folder = root,
            directoryFilter = { !it.name.startsWith("~") },
        )

        assertEquals(expectedOrder, loaded.keys.toList())
        assertTrue(loaded.containsKey(f1))
        assertTrue(loaded.containsKey(f2))
        assertFalse(loaded.containsKey(skipped))
        assertEquals(1, loaded.getValue(f1).getInt("k"))
        assertEquals(2, loaded.getValue(f2).getInt("k"))
    }

    @Test
    fun loadFromFilesRethrowsFirstErrorInOrderOrDelegatesToOnErrorOnCallerThread() {
        val root = tempDir.resolve("errors").toFile().apply { mkdirs() }
        val ok1 = File(root, "01_ok.yml").apply { writeText("a: 1\n") }
        val bad1 = File(root, "02_bad.yml").apply { writeText("bad: [unclosed\n") }
        val ok2 = File(root, "03_ok.yml").apply { writeText("b: 2\n") }
        val bad2 = File(root, "04_bad.yml").apply { writeText("bad2: [also_unclosed\n") }
        val files = listOf(ok1, bad1, ok2, bad2)

        // 默认不传 onError 时在调用线程重抛异常
        assertThrows(Throwable::class.java) {
            Configuration.loadFromFiles(files)
        }

        // 提供 onError 时必须在调用线程按原文件顺序触发，且正常文件全部保留
        val caller = Thread.currentThread()
        val failedFiles = arrayListOf<File>()
        val loaded = Configuration.loadFromFiles(
            files = files,
            onError = { file, _ ->
                assertSame(caller, Thread.currentThread())
                failedFiles += file
            },
        )
        assertEquals(listOf(bad1, bad2), failedFiles)
        assertEquals(listOf(ok1, ok2), loaded.keys.toList())
        assertEquals(1, loaded.getValue(ok1).getInt("a"))
        assertEquals(2, loaded.getValue(ok2).getInt("b"))
    }
}

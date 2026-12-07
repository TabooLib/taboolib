package taboolib.verification.common.util

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.tabooproject.reflex.ReflexClass
import taboolib.common.io.unzip
import taboolib.common.io.zip
import taboolib.common.util.CompositeClassMap
import taboolib.common.util.ResettableLazy
import taboolib.common.util.VariableReader
import taboolib.common.util.Version
import taboolib.common.util.resettableLazy
import taboolib.common5.Baffle
import taboolib.common5.Demand
import taboolib.common5.FileWatcher
import taboolib.common5.LoreMap
import taboolib.common5.Quat
import taboolib.common5.RandomList
import taboolib.common5.util.decodeBase64
import taboolib.common5.util.decodeZ85
import taboolib.common5.util.encodeBase64
import taboolib.common5.util.encodeZ85
import taboolib.common5.util.gzip
import taboolib.common5.util.parseMillis
import taboolib.common5.util.ungzipToString
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

/**
 * 合并覆盖 `common-util` 与 `common-legacy-api` 易退化的边界/并发/解析/文件系统行为。
 */
class UtilAndLegacySpec {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `Demand, VariableReader, Baffle, and Version handle quoting, unclosed braces, concurrency, and 26_x versioning`() {
        // Demand 引号内参数不泄漏
        val d = Demand("broadcast target -msg \"hello -fake --not-a-tag\" -count 3 --silent")
        assertEquals("broadcast", d.namespace)
        assertEquals(listOf("target"), d.args)
        assertEquals("hello -fake --not-a-tag", d.get("msg"))
        assertEquals("3", d.get("count"))
        assertTrue("silent" in d.tags)
        assertFalse("not-a-tag" in d.tags)
        assertEquals(null, d.get("fake"))

        // VariableReader 相邻变量、未闭合括号与自定义分隔符
        val adjacent = VariableReader().readToFlatten("{{a}}{{b}}")
        assertEquals(listOf("a", "b"), adjacent.filter { it.isVariable }.map { it.text })
        val unclosed = VariableReader().readToFlatten("prefix {{unclosed")
        assertEquals("prefix {{unclosed", unclosed.joinToString("") { if (it.isVariable) "{{${it.text}}}" else it.text })
        val custom = VariableReader("<%", "%>").readToFlatten("x=<%val%>")
        assertEquals("val", custom[1].text)
        assertTrue(custom[1].isVariable)

        // Baffle 并发隔离与计数周期
        val baffle = Baffle.of(3)
        val pool = Executors.newFixedThreadPool(4)
        val passes = AtomicInteger(0)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        try {
            repeat(4) { idx ->
                pool.submit {
                    start.await()
                    val key = "worker-$idx"
                    repeat(8) { if (baffle.hasNext(key)) passes.incrementAndGet() }
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(8, passes.get())
            baffle.reset("worker-0")
            assertFalse(baffle.hasNext("worker-0"))
        } finally {
            pool.shutdownNow()
        }

        // Version 数值比较与 3 段 26.x 语义
        assertTrue(Version("1.20.4") > Version("1.9.4"))
        assertTrue(Version("1.21.10") > Version("1.21.2"))
        assertTrue(Version("26.1.0") > Version("1.21.11"))
        assertTrue(Version("5.2").isLegacy)
        assertFalse(Version("6.5.0").isLegacy)
    }

    @Test
    fun `FileWatcher removing one listener preserves sibling file in same directory and restarts after release`() {
        val dir = tempDir.resolve("watched").toFile().apply { mkdirs() }
        val fileA = File(dir, "config.yml").apply { writeText("v=1\n", StandardCharsets.UTF_8) }
        val fileB = File(dir, "lang.yml").apply { writeText("k=1\n", StandardCharsets.UTF_8) }

        val watcher = FileWatcher(100)
        try {
            val hitsA = AtomicInteger(0)
            val latchB1 = CountDownLatch(1)
            watcher.addSimpleListener(fileA) { hitsA.incrementAndGet() }
            watcher.addSimpleListener(fileB) { latchB1.countDown() }

            watcher.removeListener(fileA)
            Thread.sleep(150)
            fileA.writeText("v=2\n", StandardCharsets.UTF_8)
            fileB.writeText("k=2\n", StandardCharsets.UTF_8)

            assertTrue(latchB1.await(3, TimeUnit.SECONDS), "Sibling fileB must still receive modify events after removing fileA")
            Thread.sleep(200)
            assertEquals(0, hitsA.get(), "Removed fileA listener must not fire")

            watcher.release()
            val latchB2 = CountDownLatch(1)
            watcher.addSimpleListener(fileB) { latchB2.countDown() }
            Thread.sleep(150)
            fileB.writeText("k=3\n", StandardCharsets.UTF_8)
            assertTrue(latchB2.await(3, TimeUnit.SECONDS), "FileWatcher must auto-restart after release()")
        } finally {
            watcher.release()
        }
    }

    @Test
    fun `Zip1 extracts explicit directory entries cleanly, blocks Zip Slip traversal, and Zip2 roundtrips bytes`() {
        val goodZip = tempDir.resolve("good.zip").toFile()
        ZipOutputStream(FileOutputStream(goodZip)).use { zos ->
            zos.putNextEntry(ZipEntry("nested/"))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("nested/deeper/"))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("nested/deeper/hello.txt"))
            zos.write("zip-ok".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        val extractDir = tempDir.resolve("extracted").toFile()
        goodZip.unzip(extractDir)
        val outFile = File(extractDir, "nested/deeper/hello.txt")
        assertTrue(outFile.isFile)
        assertEquals("zip-ok", outFile.readText(StandardCharsets.UTF_8))

        val evilZip = tempDir.resolve("evil.zip").toFile()
        ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
            zos.putNextEntry(ZipEntry("../escaped.txt"))
            zos.write("pwned".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        val safeDir = tempDir.resolve("safe").toFile()
        assertThrows(IOException::class.java) { evilZip.unzip(safeDir) }
        assertFalse(tempDir.resolve("escaped.txt").toFile().exists())

        val payload = "TabooLib-6.5-二进制往返校验".repeat(16).toByteArray(StandardCharsets.UTF_8)
        assertArrayEquals(payload, payload.zip().unzip())
    }

    @Test
    fun `ResettableLazy, CompositeClassMap, RandomList, LoreMap, codecs, parseMillis, and Quat respect edge cases`() {
        val genA = AtomicInteger(0)
        val genB = AtomicInteger(0)
        val lazyA by resettableLazy("group-alpha", synchronized = true) { genA.incrementAndGet() }
        val lazyB by resettableLazy("group-beta", synchronized = false) { genB.incrementAndGet() }
        assertEquals(1, lazyA)
        assertEquals(1, lazyB)
        ResettableLazy.reset("group-alpha")
        assertEquals(2, lazyA)
        assertEquals(1, lazyB)

        val rcString = ReflexClass.of(String::class.java)
        val rcInt = ReflexClass.of(Int::class.javaObjectType)
        val composite = CompositeClassMap(listOf(mapOf("shared" to rcString, "onlyA" to rcString), mapOf("shared" to rcInt, "onlyB" to rcInt)))
        assertEquals(rcString, composite["shared"])
        assertEquals(rcInt, composite["onlyB"])
        assertTrue(composite.containsKey("onlyA"))
        assertNull(composite["absent"])

        val rl = RandomList("never" to 0, "only" to 5)
        repeat(50) { assertEquals("only", rl.random()) }
        assertEquals("only", rl.take())
        assertNull(rl.random())

        val loreMap = LoreMap<String>(true, true, true)
        loreMap.put("物理伤害", "PHYS_DMG")
        val match = loreMap.getMatchResult("&b&l[&e属性&b]&c 物 理 伤 害: +25.5")
        assertNotNull(match)
        assertEquals("PHYS_DMG", match.obj)
        assertTrue(match.remain.contains("25.5"))

        assertEquals(90_061_000L, "1d1h1m1s".parseMillis())
        assertEquals(1_500L, "1.5s".parseMillis())
        val utf8 = "TabooLib 6.5 编码往返 1234"
        assertEquals(utf8, utf8.gzip().ungzipToString())
        assertEquals(utf8, utf8.encodeBase64().decodeBase64().toString(StandardCharsets.UTF_8))
        assertEquals("ABCD1234", "ABCD1234".encodeZ85().decodeZ85().toString(StandardCharsets.UTF_8))

        val halfAngle = Math.PI / 4.0
        val q = Quat(0.0, kotlin.math.sin(halfAngle), 0.0, kotlin.math.cos(halfAngle))
        val rotated = q.rotate(1.0, 0.0, 0.0)
        assertTrue(abs(rotated.x()) < 1e-9 && abs(rotated.y()) < 1e-9 && abs(rotated.z() + 1.0) < 1e-9)
        assertThrows(ArithmeticException::class.java) { Quat(0.0, 0.0, 0.0, 0.0).rotate(1.0, 0.0, 0.0) }
    }
}

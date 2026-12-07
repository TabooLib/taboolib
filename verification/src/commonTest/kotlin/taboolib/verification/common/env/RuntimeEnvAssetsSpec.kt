package taboolib.verification.common.env

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.tabooproject.reflex.ReflexClass
import taboolib.boot.MavenRepository.Artifact
import taboolib.common.env.RuntimeEnvAssets
import taboolib.common.env.RuntimeResource
import taboolib.common.env.RuntimeResources
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.verification.common.CommonSandbox
import taboolib.verification.common.WithCommonSandbox
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 覆盖 @RuntimeResource / RuntimeEnvAssets 真实 HTTP 下载、ZIP 解包、SHA-1 完整性校验、
 * HTML 劫持拦截、缓存命中以及轻插件/子上下文继承宿主 file-assets。
 */
@WithCommonSandbox
class RuntimeEnvAssetsSpec {

    @Test
    fun `downloads plain and zipped assets, verifies SHA-1, follows redirects, and caches on hit`(sandbox: CommonSandbox) {
        val plainBytes = "taboolib-plain-asset-payload".toByteArray(StandardCharsets.UTF_8)
        val plainSha1 = Artifact.sha1(plainBytes)
        val zippedInner = "taboolib-zipped-asset-payload-v2".toByteArray(StandardCharsets.UTF_8)
        val zippedSha1 = Artifact.sha1(zippedInner)
        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("bundle.dat"))
                zos.write(zippedInner)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val hits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            hits.incrementAndGet()
            when (ex.requestURI.path) {
                "/redirect/plain.txt" -> {
                    ex.responseHeaders.add("Location", "/real/plain.txt")
                    ex.sendResponseHeaders(302, -1)
                }
                "/real/plain.txt" -> {
                    ex.sendResponseHeaders(200, plainBytes.size.toLong())
                    ex.responseBody.use { it.write(plainBytes) }
                }
                "/real/bundle.dat.zip" -> {
                    ex.sendResponseHeaders(200, zipBytes.size.toLong())
                    ex.responseBody.use { it.write(zipBytes) }
                }
                "/corrupt.txt" -> {
                    val bad = "corrupted-bytes".toByteArray(StandardCharsets.UTF_8)
                    ex.sendResponseHeaders(200, bad.size.toLong())
                    ex.responseBody.use { it.write(bad) }
                }
                "/portal.txt" -> {
                    val html = "<html><body>Captive Portal Login</body></html>".toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                    ex.sendResponseHeaders(200, html.size.toLong())
                    ex.responseBody.use { it.write(html) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
            ex.close()
        }
        server.start()

        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val assetsDir = File(sandbox.workDir, "custom-assets")
            val envProps = "file-assets=${assetsDir.absolutePath.replace("\\", "/")}\n"
            val host = sandbox.createPlugin("HostAssets") {
                addRawEntry("META-INF/taboolib/env.properties", envProps.toByteArray(StandardCharsets.UTF_8))
            }
            // 子上下文（模拟轻插件，不带 env.properties）必须沿 parent 链继承宿主的 file-assets
            val childCl = URLClassLoader(emptyArray(), javaClass.classLoader)
            val childCtx = PluginContext("LightAssets", "1.0.0", File(sandbox.workDir, "light"), null, childCl, Any())
                .parent(host.ctx)
            try {
                val assets = RuntimeEnvAssets()
                ScopedContext.runWith(childCtx) {
                    // 1. 302 重定向 + 原始文件 SHA-1 校验
                    assets.loadAssets("sub/plain.txt", plainSha1, "$baseUrl/redirect/plain.txt", zip = false)
                    val outPlain = File(assetsDir, "sub/plain.txt")
                    assertTrue(outPlain.isFile)
                    assertArrayEquals(plainBytes, outPlain.readBytes())

                    // 2. 二次调用必须命中本地 SHA-1 缓存（0 网络请求）
                    val hitsAfterFirst = hits.get()
                    assets.loadAssets("sub/plain.txt", plainSha1, "$baseUrl/redirect/plain.txt", zip = false)
                    assertEquals(hitsAfterFirst, hits.get(), "Second call must hit local SHA-1 cache without HTTP")

                    // 3. ZIP 下载 + 解压目标条目 + SHA-1 校验 + 无临时 .zip/.part 残留
                    assets.loadAssets("", zippedSha1, "$baseUrl/real/bundle.dat", zip = true)
                    val hashStored = File(assetsDir, "${zippedSha1.substring(0, 2)}/$zippedSha1")
                    assertTrue(hashStored.isFile)
                    assertArrayEquals(zippedInner, hashStored.readBytes())
                    val leftover = hashStored.parentFile.listFiles()?.filter { it.name.endsWith(".zip") || it.name.endsWith(".part") }.orEmpty()
                    assertTrue(leftover.isEmpty(), "No temporary .zip/.part files may remain: $leftover")

                    // 4. 下载内容 SHA-1 不匹配必须拒绝，且不得将脏文件落盘
                    assertThrows(IOException::class.java) {
                        assets.loadAssets("bad.txt", plainSha1, "$baseUrl/corrupt.txt", zip = false)
                    }
                    assertFalse(File(assetsDir, "bad.txt").exists(), "Corrupted payload must never be moved to target")

                    // 5. 网关劫持返回 200 text/html 必须拒绝
                    assertThrows(IOException::class.java) {
                        assets.loadAssets("portal.txt", "", "$baseUrl/portal.txt", zip = false)
                    }
                    assertFalse(File(assetsDir, "portal.txt").exists(), "HTML error page must be rejected")

                    // 6. 空文件名配合非法短 hash 必须抛 IOException 而非 StringIndexOutOfBoundsException
                    assertThrows(IOException::class.java) {
                        assets.loadAssets("", "x", "$baseUrl/real/plain.txt", zip = false)
                    }
                }
            } finally {
                childCtx.close()
                childCl.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @RuntimeResources(
        RuntimeResource(value = "http://127.0.0.1:1/unreachable-1.bin", hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", name = "fail1.bin"),
        RuntimeResource(value = "http://127.0.0.1:1/unreachable-2.bin", hash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", name = "fail2.bin"),
    )
    class MultiAssetHolder

    @Test
    fun `loadAssets attempts all sibling @RuntimeResources and attaches suppressed failures`(sandbox: CommonSandbox) {
        val host = sandbox.createPlugin("SiblingAssets") {
            val dir = File(sandbox.workDir, "sibling-assets").absolutePath.replace("\\", "/")
            addRawEntry("META-INF/taboolib/env.properties", "file-assets=$dir\n".toByteArray(StandardCharsets.UTF_8))
        }
        val assets = RuntimeEnvAssets()
        val holder = ReflexClass.of(MultiAssetHolder::class.java)
        val thrown = assertThrows(IOException::class.java) {
            host.scoped { assets.loadAssets(holder) }
        }
        assertEquals(1, thrown.suppressed.size, "Second sibling failure must be attempted and attached as suppressed")
    }
}

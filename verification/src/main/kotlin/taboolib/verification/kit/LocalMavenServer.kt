package taboolib.verification.kit

import com.sun.net.httpserver.HttpServer
import taboolib.boot.MavenRepository.Artifact
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 100% 离线本地回环 HTTP Maven 仓库：
 * 直接挂载本次构建的全部模块 shadowJar + 本地 Gradle 缓存三方依赖 + `.sha1`，供 L2 重定位与 L3 真服冷启动复用。
 */
class LocalMavenServer(index: VerificationIndex) : Closeable {

    private val repoFiles = LinkedHashMap<String, ByteArray>()
    private val requestCounter = AtomicInteger(0)
    private val server: HttpServer
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "verification-maven-http").apply { isDaemon = true }
    }

    val url: String
    val requestCount: Int get() = requestCounter.get()

    init {
        for ((artifactId, jar) in index.moduleJars) {
            registerArtifact("io.izzel.taboolib", artifactId, index.version, jar)
        }
        for ((coord, jar) in index.depFixtures) {
            val parts = coord.split(':')
            require(parts.size == 3) { "Invalid dep fixture coordinate: $coord" }
            registerArtifact(parts[0], parts[1], parts[2], jar)
        }
        // 提供离线测试静态资源（供 L3 RuntimeEnvAssets 真服下载/解压/缓存命中校验）
        val plainAsset = PROBE_PLAIN_ASSET_TEXT.toByteArray(StandardCharsets.UTF_8)
        repoFiles["assets/probe-asset.txt"] = plainAsset
        val packedAsset = PROBE_PACKED_ASSET_TEXT.toByteArray(StandardCharsets.UTF_8)
        repoFiles["assets/probe-packed.dat.zip"] = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("probe-packed.dat"))
                zos.write(packedAsset)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/") { ex ->
            requestCounter.incrementAndGet()
            val reqPath = ex.requestURI.path.removePrefix("/")
            val payload = repoFiles[reqPath]
            if (payload == null) {
                ex.sendResponseHeaders(404, -1)
                ex.close()
                return@createContext
            }
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        server.start()
        url = "http://127.0.0.1:${server.address.port}"
    }

    private fun registerArtifact(group: String, artifact: String, version: String, file: File) {
        val bytes = Files.readAllBytes(file.toPath())
        val basePath = "${group.replace('.', '/')}/$artifact/$version/$artifact-$version.jar"
        repoFiles[basePath] = bytes
        repoFiles["$basePath.sha1"] = Artifact.sha1(bytes).toByteArray(StandardCharsets.UTF_8)
    }

    override fun close() {
        runCatching { server.stop(0) }
        runCatching { executor.shutdownNow() }
    }

    companion object {
        const val PROBE_PLAIN_ASSET_TEXT = "taboolib-live-runtime-asset-v1"
        const val PROBE_PACKED_ASSET_TEXT = "taboolib-live-zipped-asset-v1"
    }
}

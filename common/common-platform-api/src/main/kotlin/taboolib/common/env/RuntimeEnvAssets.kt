package taboolib.common.env

import org.tabooproject.reflex.ReflexClass
import taboolib.boot.Environment
import taboolib.boot.MavenRepository.Artifact
import taboolib.common.TabooLib
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile

class RuntimeEnvAssets {

    private fun resolveAssetsDir(): String {
        val env = RuntimeEnv.ENV_DEPENDENCY.currentEnv()
        return env.getProperty("file-assets", Environment.fileAssets())
    }

    fun getAssets(clazz: ReflexClass): List<ParsedResource> {
        return buildList {
            clazz.getAnnotationIfPresent(RuntimeResource::class.java)?.let {
                add(ParsedResource(it.properties()))
            }
            clazz.getAnnotationIfPresent(RuntimeResources::class.java)?.let { multi ->
                multi.mapList("value").forEach { add(ParsedResource(it)) }
            }
        }
    }

    @Throws(IOException::class)
    fun loadAssets(clazz: ReflexClass): Int {
        val resources = getAssets(clazz)
        var firstFailure: IOException? = null
        for (resource in resources) {
            try {
                loadAssets(resource.name(), resource.hash(), resource.value(), resource.zip())
            } catch (ex: IOException) {
                if (firstFailure == null) {
                    firstFailure = ex
                } else {
                    firstFailure.addSuppressed(ex)
                }
            }
        }
        if (firstFailure != null) {
            throw firstFailure
        }
        return resources.size
    }

    /**
     * 下载资源文件到 assets 目录下
     *
     * @param name 文件名
     * @param hash 文件的 SHA-1（如果是压缩包，则为原始文件的 SHA-1）
     * @param url  文件下载地址
     * @param zip  是否为压缩包格式
     */
    @Throws(IOException::class)
    fun loadAssets(name: String, hash: String, url: String, zip: Boolean) {
        val assetsDir = resolveAssetsDir()
        val file = if (name.isEmpty()) {
            if (hash.length < 2) {
                throw IOException("Invalid asset hash '$hash' for $url")
            }
            File(assetsDir, "${hash.substring(0, 2)}/$hash")
        } else {
            File(assetsDir, name)
        }
        if (file.isFile && (hash.isEmpty() || Artifact.sha1(file).equals(hash, ignoreCase = true))) {
            return
        }
        file.parentFile?.mkdirs()
        val fileName = url.substringAfterLast('/')
        TabooLib.println(TabooLib.t("正在下载资源 ... {0}", "Downloading assets ... {0}"), fileName)
        if (zip) {
            val cacheFile = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.zip")
            try {
                downloadAtomic("$url.zip", cacheFile, expectedSha1 = null)
                ZipFile(cacheFile).use { zipFile ->
                    val entry = zipFile.getEntry(fileName)
                        ?: throw IOException("Missing zip entry $fileName in $url.zip")
                    val tmp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.part")
                    try {
                        zipFile.getInputStream(entry).use { input ->
                            copyToFile(input, tmp)
                        }
                        verifySha1(tmp, hash, "$url.zip!$fileName")
                        Artifact.atomicMove(tmp, file)
                    } finally {
                        if (tmp.exists()) tmp.delete()
                    }
                }
            } finally {
                if (cacheFile.exists()) cacheFile.delete()
            }
        } else {
            downloadAtomic(url, file, expectedSha1 = hash.takeIf { it.isNotEmpty() })
        }
    }

    companion object {

        @Throws(IOException::class)
        private fun verifySha1(file: File, expectedHash: String, source: String) {
            if (expectedHash.isEmpty()) return
            val actual = Artifact.sha1(file)
            if (!actual.equals(expectedHash, ignoreCase = true)) {
                throw IOException("SHA-1 mismatch for $source: expected=$expectedHash actual=$actual")
            }
        }

        @Throws(IOException::class)
        private fun downloadAtomic(urlStr: String, out: File, expectedSha1: String?) {
            val tmp = File(out.parentFile, "${out.name}.${UUID.randomUUID()}.part")
            try {
                val opened = openConnection(urlStr)
                try {
                    opened.stream.use { input ->
                        copyToFile(input, tmp)
                    }
                } finally {
                    opened.http?.disconnect()
                }
                if (expectedSha1 != null) {
                    verifySha1(tmp, expectedSha1, urlStr)
                }
                Artifact.atomicMove(tmp, out)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }

        private class OpenedStream(val stream: InputStream, val http: HttpURLConnection?)

        @Throws(IOException::class)
        private fun openConnection(rawUrl: String): OpenedStream {
            var current = rawUrl
            repeat(6) {
                val conn = URI.create(current).toURL().openConnection().apply {
                    connectTimeout = Environment.downloadConnectTimeoutMs()
                    readTimeout = Environment.downloadReadTimeoutMs()
                }
                val http = conn as? HttpURLConnection ?: return OpenedStream(conn.getInputStream(), null)
                http.instanceFollowRedirects = false
                val code = http.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val loc = http.getHeaderField("Location")?.trim()
                    http.disconnect()
                    if (loc.isNullOrEmpty()) {
                        throw IOException("HTTP $code without Location for $current")
                    }
                    current = try {
                        URI(current).resolve(loc).toString()
                    } catch (ex: URISyntaxException) {
                        throw IOException("Invalid redirect Location $loc from $current", ex)
                    } catch (ex: IllegalArgumentException) {
                        throw IOException("Invalid redirect Location $loc from $current", ex)
                    }
                    return@repeat
                }
                val contentType = http.contentType
                if (code >= 400) {
                    http.disconnect()
                    throw IOException("HTTP $code for $current")
                }
                if (contentType != null && contentType.lowercase(Locale.ROOT).contains("text/html")) {
                    http.disconnect()
                    throw IOException("Unexpected HTML response for $current")
                }
                return OpenedStream(http.inputStream, http)
            }
            throw IOException("Too many redirects for $rawUrl")
        }

        @Throws(IOException::class)
        private fun copyToFile(input: InputStream, out: File) {
            Files.newOutputStream(out.toPath()).use { output ->
                input.copyTo(output, bufferSize = 8192)
            }
        }
    }
}

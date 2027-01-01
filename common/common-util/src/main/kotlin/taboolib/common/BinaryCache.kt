package taboolib.common

import taboolib.boot.Environment
import taboolib.common.io.digest
import taboolib.common.io.groupId
import taboolib.common.io.isDevelopmentMode
import taboolib.common.io.newFile
import taboolib.common.io.toLocalFile
import taboolib.common.util.t
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.io.File

object BinaryCache {

    /** 当前运行态源码文件（正确解码 URI，避免空格或 jar: 协议路径失真） */
    val primarySrcFile: File = run {
        val loc = TabooLib::class.java.protectionDomain?.codeSource?.location
        if (loc != null) {
            runCatching { loc.toLocalFile() }.getOrElse { File(loc.path) }
        } else {
            File(".")
        }
    }

    /** 当前插件源码的内容摘要（延迟计算，避免共享核加载期无谓触发整包 SHA-1 与堆外缓冲分配） */
    val primarySrcDigest: String by lazy {
        try {
            fastFileFingerprint(primarySrcFile)
        } catch (ex: Throwable) {
            "unknown"
        }
    }

    /** 当前插件源码的缓存标识，避免相同 groupId 的插件共用缓存文件 */
    val primarySrcId = try {
        primarySrcFile.absolutePath.digest().take(8)
    } catch (ex: Throwable) {
        "unknown"
    }

    /** 扫描格式版本标识（与当前 JVM 主版本共同构成扫描缓存与注入缓存的联合失效校验键） */
    const val SCAN_FORMAT_VERSION = "scan-mr1"

    /** 当前 JVM 主版本号（兼容 JDK 8~25 的 java.specification.version） */
    fun currentJvmMajorVersion(): Int {
        val spec = System.getProperty("java.specification.version") ?: return 8
        return if (spec.startsWith("1.")) {
            spec.substring(2).substringBefore('.').toIntOrNull() ?: 8
        } else {
            spec.substringBefore('.').toIntOrNull() ?: 8
        }
    }

    /** 扫描层与平台注入层共用的扫描格式 + 有效 MR-JAR JVM 版本标识（例如 "scan-mr1-jvm21"） */
    fun scanRuntimeTag(): String {
        return "$SCAN_FORMAT_VERSION-jvm${currentJvmMajorVersion()}"
    }

    /** 当前插件源码与 TabooLib 版本、扫描格式及有效 MR 版本共同组成的缓存版本 */
    val primarySrcVersion: String
        get() = "${Environment.version()}:$primarySrcDigest:${scanRuntimeTag()}"

    private val CACHE_ID_KEY = ContextKey.of<String>("BinaryCache.cacheId")
    private val CACHE_VERSION_KEY = ContextKey.of<String>("BinaryCache.cacheVersion")
    private val CACHE_SOURCE_PATH_KEY = ContextKey.of<String>("BinaryCache.sourcePath")

    /**
     * 为动态副本（如热拔插子模块的 staging JAR）绑定稳定的源路径，避免每次热重载变更缓存文件名导致缓存堆积与温启失配。
     */
    fun bindSourcePath(ctx: PluginContext, sourcePath: String) {
        ctx.put(CACHE_SOURCE_PATH_KEY, sourcePath)
    }

    /** 按 PluginContext 生成隔离的缓存标识，避免多插件共享核共用同一注入缓存文件 */
    fun cacheIdFor(ctx: PluginContext): String {
        return ctx.getOrPut(CACHE_ID_KEY) {
            val identityPath = ctx.get(CACHE_SOURCE_PATH_KEY) ?: ctx.jarFile?.takeIf { it.exists() }?.absolutePath
            cacheIdFor(ctx.pluginId, identityPath)
        }
    }

    /** 按插件 ID 与稳定源路径生成隔离的缓存标识（无需构造 [PluginContext]） */
    fun cacheIdFor(pluginId: String, identityPath: String?): String {
        val safeId = pluginId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        if (identityPath != null) {
            val pathHash = try {
                identityPath.digest().take(8)
            } catch (_: Throwable) {
                "unknown"
            }
            return "$safeId-$pathHash"
        }
        return "$safeId-$primarySrcId"
    }

    private val fileDigestMemo = java.util.concurrent.ConcurrentHashMap<String, String>()
    private const val FAST_HEAD_BYTES = 8 * 1024
    private const val FAST_TAIL_BYTES = 64 * 1024

    /**
     * 快速 JAR/文件指纹（零 DirectByteBuffer、免全盘扫描）：
     * - 文件 <= 64KB：直接对完整内容算 SHA-1；
     * - 文件 > 64KB：对文件长度、修改时间、头部 8KB 与尾部 64KB（覆盖 ZIP End of Central Directory 及各条目 CRC-32/尺寸/偏移）计算 SHA-1。
     * 避免 60+ 插件温启动时重复全量读盘数百 MB。
     */
    fun fastFileFingerprint(file: File): String {
        val attrs = java.nio.file.Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
        val size = attrs.size()
        val mtime = attrs.lastModifiedTime().toMillis()
        val md = java.security.MessageDigest.getInstance("SHA-1")
        val meta = "f1:$size:$mtime:".toByteArray(Charsets.UTF_8)
        md.update(meta)
        java.io.RandomAccessFile(file, "r").use { raf ->
            if (size <= FAST_TAIL_BYTES) {
                val buf = ByteArray(size.toInt())
                raf.readFully(buf)
                md.update(buf)
            } else {
                val head = ByteArray(FAST_HEAD_BYTES)
                raf.readFully(head)
                md.update(head)
                raf.seek(size - FAST_TAIL_BYTES)
                val tail = ByteArray(FAST_TAIL_BYTES)
                raf.readFully(tail)
                md.update(tail)
            }
        }
        val bytes = md.digest()
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return "f1-" + String(hex)
    }

    /** 带进程内 (path, length, lastModified) 记忆化的文件快速指纹计算 */
    fun cachedFileDigest(file: File): String {
        val attrs = java.nio.file.Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
        val key = "${file.absolutePath}|${attrs.size()}|${attrs.lastModifiedTime().toMillis()}"
        return fileDigestMemo.computeIfAbsent(key) { fastFileFingerprint(file) }
    }

    /** 按 PluginContext 生成隔离的缓存版本号（TabooLib 版本 + 插件 JAR 摘要 + 共享 CorePool 摘要 + 扫描格式与有效 MR 版本标识） */
    fun cacheVersionFor(ctx: PluginContext): String {
        return ctx.getOrPut(CACHE_VERSION_KEY) {
            cacheVersionFor(ctx.jarFile)
        }
    }

    /** 按插件 JAR 文件计算隔离的缓存版本号（无需构造 [PluginContext]） */
    fun cacheVersionFor(jar: File?): String {
        if (jar != null && jar.isFile) {
            val digest = try {
                cachedFileDigest(jar)
            } catch (_: Throwable) {
                "unknown"
            }
            val scanTag = scanRuntimeTag()
            val coreDigest = taboolib.common.io.sharedCoreJarsDigest()
            return if (coreDigest.isEmpty()) {
                "${Environment.version()}:$digest:$scanTag"
            } else {
                "${Environment.version()}:$digest:$coreDigest:$scanTag"
            }
        }
        return primarySrcVersion
    }

    fun <T> read(name: String, version: String, block: (bytes: ByteArray) -> T): T? {
        // 是否有缓存文件
        val cacheFile = getCacheFile().resolve("binary/${name}.cache")
        if (cacheFile.exists() && !isDevelopmentMode) {
            // 检查版本
            val metaFile = getCacheFile().resolve("binary/${name}.cache.sha1")
            val sha1 = if (metaFile.exists()) metaFile.readText() else ""
            if (sha1 == version) {
                // 从缓存中读取
                try {
                    return block(cacheFile.readBytes())
                } catch (ex: Throwable) {
                    TabooLib.warning(
                        """
                            无法从缓存文件 "${cacheFile.name}" 中读取类信息。
                            Failed to read class information from cache file "${cacheFile.name}".
                        """.t()
                    )
                    ex.printStackTrace()
                    drop(name)
                }
            }
        }
        return null
    }

    fun save(name: String, version: String, bytes: ByteArray) {
        save(name, version) { bytes }
    }

    fun save(name: String, version: String, block: () -> ByteArray) {
        val cacheFile = getCacheFile().resolve("binary/${name}.cache")
        val metaFile = getCacheFile().resolve("binary/${name}.cache.sha1")
        try {
            newFile(cacheFile).writeBytes(block())
            newFile(metaFile).writeText(version)
        } catch (ex: Throwable) {
            TabooLib.warning(
                """
                    无法将类信息写入缓存文件 "${cacheFile.name}"。
                    Failed to write class information to cache file "${cacheFile.name}".
                """.t()
            )
            ex.printStackTrace()
        }
    }

    fun drop(name: String) {
        try {
            getCacheFile().resolve("binary/${name}.cache").delete()
            getCacheFile().resolve("binary/${name}.cache.sha1").delete()
        } catch (ex: Throwable) {
            ex.printStackTrace()
        }
    }

    fun getCacheFile(): File {
        val file = File("cache/taboolib/${groupId}")
        if (!file.exists()) {
            file.mkdirs()
        }
        return file
    }
}

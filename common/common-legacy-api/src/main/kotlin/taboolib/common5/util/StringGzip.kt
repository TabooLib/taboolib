package taboolib.common5.util

import taboolib.common.io.unzip
import taboolib.common.io.zip
import java.nio.charset.StandardCharsets

/**
 * 将字节数组使用 GZIP 压缩
 *
 * @param bufferSize 缓冲区大小（兼容旧签名保留参数）
 * @return 压缩后的字节数组
 */
@Suppress("UNUSED_PARAMETER")
fun ByteArray.gzip(bufferSize: Int = 1024): ByteArray {
    return zip()
}

/**
 * 将字符串使用 GZIP 压缩
 *
 * @param bufferSize 缓冲区大小（兼容旧签名保留参数）
 * @return 压缩后的字节数组
 */
fun String.gzip(bufferSize: Int = 1024): ByteArray {
    return toByteArray(StandardCharsets.UTF_8).gzip(bufferSize)
}

/**
 * 将 GZIP 压缩的字节数组解压缩
 *
 * @param bufferSize 缓冲区大小（兼容旧签名保留参数）
 * @return 解压缩后的字节数组
 */
@Suppress("UNUSED_PARAMETER")
fun ByteArray.ungzip(bufferSize: Int = 1024): ByteArray {
    return unzip()
}

/**
 * 将 GZIP 压缩的字节数组解压缩为字符串
 *
 * @param bufferSize 缓冲区大小（兼容旧签名保留参数）
 * @return 解压缩后的字符串（UTF-8 编码）
 */
fun ByteArray.ungzipToString(bufferSize: Int = 1024): String {
    return String(ungzip(bufferSize), StandardCharsets.UTF_8)
}

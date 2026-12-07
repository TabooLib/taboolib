package taboolib.common.io

import java.io.File
import java.io.FileInputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 取字符串的数字签名
 *
 * @param algorithm 算法类型（可使用：md5, sha-1, sha-256 等）
 * @return 数字签名
 */
fun String.digest(algorithm: String = "sha-1"): String {
    return toByteArray(StandardCharsets.UTF_8).digest(algorithm)
}

/**
 * 取 ByteArray 的数字签名
 * @param algorithm 算法类型（可使用：md5, sha-1, sha-256 等）
 * @return 数字签名
 */
fun ByteArray.digest(algorithm: String = "sha-1"): String {
    val digest = MessageDigest.getInstance(algorithm)
    digest.update(this)
    return BigInteger(1, digest.digest()).toString(16)
}

/**
 * 取文件的数字签名
 *
 * @param algorithm 算法类型（可使用：md5, sha-1, sha-256 等）
 * @return 数字签名
 */
fun File.digest(algorithm: String = "sha-1"): String {
    return FileInputStream(this).use { input ->
        val digest = MessageDigest.getInstance(algorithm)
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            digest.update(buffer, 0, read)
        }
        BigInteger(1, digest.digest()).toString(16)
    }
}
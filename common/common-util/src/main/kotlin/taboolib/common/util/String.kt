package taboolib.common.util

/**
 * 替换字符串中的变量 {0}, {1}
 */
fun String.replaceWithOrder(vararg args: Any): String {
    if (args.isEmpty() || isEmpty()) {
        return this
    }
    val chars = toCharArray()
    val builder = StringBuilder(length)
    var i = 0
    while (i < chars.size) {
        val mark = i
        if (chars[i] == '{') {
            var num = 0
            val alias = StringBuilder()
            while (i + 1 < chars.size && chars[i + 1] != '}') {
                i++
                if (Character.isDigit(chars[i]) && alias.isEmpty()) {
                    num *= 10
                    num += chars[i] - '0'
                } else {
                    alias.append(chars[i])
                }
            }
            if (i != mark && i + 1 < chars.size && chars[i + 1] == '}') {
                i++
                if (alias.isNotEmpty()) {
                    val str = alias.toString()
                    builder.append((args.firstOrNull { it is Pair<*, *> && it.second == str } as? Pair<*, *>)?.first ?: "{$str}")
                } else {
                    builder.append(args.getOrNull(num) ?: "{$num}")
                }
            } else {
                i = mark
            }
        }
        if (mark == i) {
            builder.append(chars[i])
        }
        i++
    }
    return builder.toString()
}

/**
 * 解码 Unicode
 */
fun String.decodeUnicode(): String {
    if (indexOf("\\u") < 0) {
        return this
    }
    val builder = StringBuilder(length)
    var i = 0
    while (i < length) {
        val c = this[i]
        if (c == '\\' && i + 1 < length && this[i + 1] == 'u') {
            val hex = substring(i + 2, i + 6)
            builder.append(hex.toInt(16).toChar())
            i += 6
        } else {
            builder.append(c)
            i++
        }
    }
    return builder.toString()
}

/**
 * 按 BOM 识别编码并将字节数组解码为字符串，无 BOM 时按 UTF-8 解码。
 */
fun ByteArray.decodeText(): String {
    if (isEmpty()) return ""
    val b0 = this[0].toInt() and 0xFF
    val b1 = if (size > 1) this[1].toInt() and 0xFF else -1
    val b2 = if (size > 2) this[2].toInt() and 0xFF else -1
    val b3 = if (size > 3) this[3].toInt() and 0xFF else -1
    return when {
        b0 == 0xEF && b1 == 0xBB && b2 == 0xBF -> String(this, 3, size - 3, Charsets.UTF_8)
        b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF -> String(this, 4, size - 4, Charsets.UTF_32BE)
        b0 == 0xFF && b1 == 0xFE && b2 == 0x00 && b3 == 0x00 -> String(this, 4, size - 4, Charsets.UTF_32LE)
        b0 == 0xFE && b1 == 0xFF -> String(this, 2, size - 2, Charsets.UTF_16BE)
        b0 == 0xFF && b1 == 0xFE -> String(this, 2, size - 2, Charsets.UTF_16LE)
        else -> String(this, Charsets.UTF_8)
    }
}
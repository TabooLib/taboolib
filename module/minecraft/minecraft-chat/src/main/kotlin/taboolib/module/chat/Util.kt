package taboolib.module.chat

import net.md_5.bungee.api.ChatColor
import taboolib.common.TabooLib
import taboolib.common.platform.function.warning
import taboolib.common.util.orNull
import taboolib.common.util.t
import kotlin.math.ceil

const val EMPTY_TEXT = "{\"text\":\"\"}"

val Int.red: Int
    get() = (this shr 16) and 0xFF

val Int.green: Int
    get() = (this shr 8) and 0xFF

val Int.blue: Int
    get() = this and 0xFF

fun Int.mix(next: Int, d: Double): Int {
    val r = (this.red * (1 - d) + next.red * d).toInt()
    val g = (this.green * (1 - d) + next.green * d).toInt()
    val b = (this.blue * (1 - d) + next.blue * d).toInt()
    return (r shl 16) or (g shl 8) or b
}

/**
 * String 快速转 SimpleComponent
 */
fun String.component() = Components.parseSimple(this)

/**
 * 对字符串上色
 */
fun String.colored() = HexColor.translate(this)

/**
 * 对字符串去色
 */
fun String.uncolored() = ChatColor.stripColor(this.colored())!!

/**
 * 对列表上色
 */
fun List<String>.colored() = map { it.colored() }

/**
 * 对列表去色
 */
fun List<String>.uncolored() = map { it.uncolored() }

/**
 * 获取颜色
 */
fun String.parseToHexColor(): Int {
    // HEX: #ffffff
    if (startsWith('#')) {
        return substring(1).toIntOrNull(16) ?: 0
    }
    // RGB: 255,255,255
    if (contains(',')) {
        val parts = split(',')
        if (parts.size >= 3) {
            val r = (parts[0].trim().toIntOrNull() ?: 0).coerceIn(0, 255)
            val g = (parts[1].trim().toIntOrNull() ?: 0).coerceIn(0, 255)
            val b = (parts[2].trim().toIntOrNull() ?: 0).coerceIn(0, 255)
            return (r shl 16) or (g shl 8) or b
        }
    }
    // RGB: 255-255-255
    if (contains('-')) {
        val parts = split('-')
        if (parts.size >= 3) {
            val r = (parts[0].trim().toIntOrNull() ?: 0).coerceIn(0, 255)
            val g = (parts[1].trim().toIntOrNull() ?: 0).coerceIn(0, 255)
            val b = (parts[2].trim().toIntOrNull() ?: 0).coerceIn(0, 255)
            return (r shl 16) or (g shl 8) or b
        }
    }
    // NAMED: white
    val knownColor = StandardColors.match(this)
    if (knownColor.orNull()?.chatColor?.color != null) {
        return knownColor.get().chatColor.color.rgb
    }
    val msg = """
        $this 不是一个颜色。
        $this is not a color.
        """.t()
    val ctx = TabooLib.activeContextOrNull()
    if (ctx != null) {
        warning(msg, ctx = ctx)
    } else {
        TabooLib.warning(msg)
    }
    return 0
}

/**
 * 创建渐变颜色
 */
fun String.toGradientColor(colors: List<Int>): String {
    if (isEmpty() || colors.isEmpty()) {
        return this
    }
    if (colors.size == 1) {
        return "${HexColor.getColorCode(colors[0])}$this"
    }
    // 每个颜色的长度
    val step = ceil(length.toDouble() / (colors.size - 1)).toInt().coerceAtLeast(1)
    // 生成过渡颜色
    val gradientText = StringBuilder()
    forEachIndexed { index, c ->
        val current = colors[index / step]
        val next = colors[(index / step + 1).coerceAtMost(colors.size - 1)]
        val position = index % step
        val percent = position.toDouble() / step
        val color = current.mix(next, percent)
        gradientText.append("${HexColor.getColorCode(color)}$c")
    }
    return gradientText.toString()
}

/**
 * 渐变色处理
 */
fun List<Int>.gradientColor(position: Double): Int {
    if (isEmpty()) throw IllegalArgumentException("Color list must not be empty")
    if (size == 1) return first()
    // 确保 position 在 0 和 1 之间
    val pos = position.coerceIn(0.0, 1.0) * (size - 1)
    val index = pos.toInt()
    val fractionalPart = pos - index
    // 处理边界情况
    if (index >= size - 1) {
        return last()
    }
    // 解析当前颜色和下一个颜色的 RGB 分量
    val startColor = this[index]
    val endColor = this[index + 1]
    val startR = (startColor shr 16) and 0xFF
    val startG = (startColor shr 8) and 0xFF
    val startB = startColor and 0xFF
    val endR = (endColor shr 16) and 0xFF
    val endG = (endColor shr 8) and 0xFF
    val endB = endColor and 0xFF
    // 计算渐变色的 RGB 分量
    val r = (startR + (endR - startR) * fractionalPart).toInt()
    val g = (startG + (endG - startG) * fractionalPart).toInt()
    val b = (startB + (endB - startB) * fractionalPart).toInt()
    // 将 RGB 分量转换回整数形式的颜色值
    return (r shl 16) + (g shl 8) + b
}
package taboolib.module.incision.api

/**
 * 描述符工具 — 把用户写的宽松描述符规范为 JVM 描述符。
 *
 * 支持：
 * - 完整 `类#方法名(Ljava/lang/String;)V`
 * - 通配实参 `类#方法名(*)` → 后期 scope 匹配
 * - `{version}` 占位符（需与 NMS resolver 协同）
 * - 短描述符 `String, int` → `Ljava/lang/String;I`
 */
object DescriptorCodec {

    private val primitives = mapOf(
        "void" to "V", "boolean" to "Z", "byte" to "B", "short" to "S",
        "int" to "I", "long" to "J", "float" to "F", "double" to "D", "char" to "C",
    )

    /**
     * 把 `类#方法名(参数)返回` 拆成 owner / name / 方法描述符。
     * 返回 null 表示解析失败（不抛异常，交给上游决定处理方式）。
     */
    fun parseMethod(raw: String): Parsed? {
        val hash = raw.indexOf('#')
        if (hash <= 0 || hash == raw.length - 1) return null
        val owner = raw.substring(0, hash).trim().takeIf { it.isNotEmpty() }?.replace('.', '/') ?: return null
        val rest = raw.substring(hash + 1).trim()
        if (rest.isEmpty()) return null
        val paren = rest.indexOf('(')
        if (paren <= 0) return null
        val close = rest.indexOf(')', paren)
        if (close < 0) return null
        val name = rest.substring(0, paren)
        if (name.isBlank() || name.any(Char::isWhitespace)) return null
        val argsPart = rest.substring(paren + 1, close)
        val retPart = rest.substring(close + 1).ifBlank { if (argsPart == "*") "*" else "V" }
        val argsDesc = encodeArgs(argsPart)
        val retDesc = encodeType(retPart)
        return Parsed(owner, name, "($argsDesc)$retDesc")
    }

    fun parseField(raw: String): ParsedField? {
        val hash = raw.indexOf('#')
        if (hash < 0) return null
        val owner = raw.substring(0, hash).replace('.', '/')
        val rest = raw.substring(hash + 1)
        val colon = rest.indexOf(':')
        if (colon < 0) return null
        val name = rest.substring(0, colon)
        val type = rest.substring(colon + 1)
        return ParsedField(owner, name, encodeType(type))
    }

    private fun encodeArgs(args: String): String {
        if (args.isBlank() || args == "*") return args
        return args.split(',').filter { it.isNotBlank() }.joinToString("") { encodeType(it.trim()) }
    }

    private val jvmPrimitiveDescriptors = setOf("V", "Z", "B", "S", "I", "J", "F", "D", "C")

    fun encodeType(raw: String): String {
        if (raw == "*") return "*"
        var arr = 0
        var t = raw
        while (t.endsWith("[]")) { arr++; t = t.dropLast(2) }
        val base = primitives[t] ?: when {
            t.length == 1 && t in jvmPrimitiveDescriptors -> t
            t.startsWith("L") && t.endsWith(";") -> t
            else -> "L${t.replace('.', '/')};"
        }
        return "[".repeat(arr) + base
    }

    /** 描述符是否含通配段（`(*)`、`(*)*`、`(I)*` 等）。 */
    fun isPattern(descriptor: String): Boolean = descriptor.contains('*')

    /**
     * 判断声明描述符（可含通配）是否匹配实际 JVM 描述符。
     *
     * 织入、Site 织入、伴生方法体生成与 dispatcher 挂链必须共用此规则，
     * 否则同一个通配声明会在不同阶段命中不同的重载集合。
     * - 完全相同即匹配
     * - 参数段 `*` 匹配任意参数；返回段 `*` 匹配任意返回值
     * - 兼容历史写法 `(*)`（未写返回值，视为任意）
     */
    fun matchesPattern(pattern: String, actual: String): Boolean {
        if (pattern == actual) return true
        if (!isPattern(pattern)) return false
        val pClose = pattern.indexOf(')')
        val aClose = actual.indexOf(')')
        if (!pattern.startsWith('(') || pClose < 0 || !actual.startsWith('(') || aClose < 0) return false
        val pArgs = pattern.substring(1, pClose)
        val pRet = pattern.substring(pClose + 1)
        val argsOk = pArgs == "*" || pArgs == actual.substring(1, aClose)
        val retOk = pRet == "*" || (pRet.isEmpty() && pArgs == "*") || pRet == actual.substring(aClose + 1)
        return argsOk && retOk
    }

    data class Parsed(val owner: String, val name: String, val descriptor: String) {
        fun toCoordinate() = MethodCoordinate(owner, name, descriptor)
    }
    data class ParsedField(val owner: String, val name: String, val descriptor: String)
}

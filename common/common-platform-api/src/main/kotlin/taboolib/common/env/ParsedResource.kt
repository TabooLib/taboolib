package taboolib.common.env

class ParsedResource(annotation: Map<String, Any?>) {

    private val value: String = annotation["value"] as String
    private val hash: String = annotation["hash"] as String
    private val name: String = annotation["name"] as String
    private val tag: String = annotation.getOrDefault("tag", "") as String
    private val zip: Boolean = annotation.getOrDefault("zip", false) as Boolean

    fun value(): String {
        return value
    }

    fun hash(): String {
        return hash
    }

    fun name(): String {
        return name
    }

    fun tag(): String {
        return tag
    }

    fun zip(): Boolean {
        return zip
    }

    override fun toString(): String {
        return "Resource{value='$value', hash='$hash', name='$name', tag='$tag', zip=$zip}"
    }
}

package taboolib.common.env

import org.tabooproject.reflex.LazyEnum

class ParsedDependency(
    private val value: String,
    private val test: String,
    private val repository: String,
    private val transitive: Boolean,
    private val ignoreOptional: Boolean,
    private val ignoreException: Boolean,
    private val scopes: List<DependencyScope>,
    private val relocate: List<String>,
    private val external: Boolean,
    private val excludes: List<String>,
) {

    @Suppress("UNCHECKED_CAST")
    constructor(map: Map<String, Any?>) : this(
        value = map["value"] as String,
        test = map.getOrDefault("test", "") as String,
        repository = map.getOrDefault("repository", "") as String,
        transitive = map.getOrDefault("transitive", true) as Boolean,
        ignoreOptional = map.getOrDefault("ignoreOptional", true) as Boolean,
        ignoreException = map.getOrDefault("ignoreException", false) as Boolean,
        scopes = buildList {
            add(DependencyScope.RUNTIME)
            add(DependencyScope.COMPILE)
            (map["scopes"] as? List<LazyEnum>)?.forEach { add(it.instance as DependencyScope) }
        },
        relocate = (map["relocate"] as? List<String>) ?: emptyList(),
        external = map.getOrDefault("external", true) as Boolean,
        excludes = (map["excludes"] as? List<String>) ?: emptyList(),
    )

    fun value(): String {
        return value
    }

    fun test(): String {
        return test
    }

    fun repository(): String {
        return repository
    }

    fun transitive(): Boolean {
        return transitive
    }

    fun ignoreOptional(): Boolean {
        return ignoreOptional
    }

    fun ignoreException(): Boolean {
        return ignoreException
    }

    fun scopes(): List<DependencyScope> {
        return scopes
    }

    fun relocate(): List<String> {
        return relocate
    }

    fun external(): Boolean {
        return external
    }

    fun excludes(): List<String> {
        return excludes
    }

    override fun toString(): String {
        return "ParsedDependency{value='$value', test='$test', repository='$repository', transitive=$transitive, " +
            "ignoreOptional=$ignoreOptional, ignoreException=$ignoreException, scopes=$scopes, " +
            "relocate=$relocate, external=$external, exclude=$excludes}"
    }
}

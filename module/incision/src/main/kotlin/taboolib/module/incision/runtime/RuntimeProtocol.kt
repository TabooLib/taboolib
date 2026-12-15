package taboolib.module.incision.runtime

/** Capability negotiation is independent of Gate ABI number. Old runtimes never gain invented capabilities. */
object RuntimeProtocol {
    enum class Mode { LEGACY, COOPERATIVE, STRICT }
    private val modes = java.util.WeakHashMap<ClassLoader, Mode>()

    @Synchronized fun configure(loader: ClassLoader, mode: Mode) { modes[loader] = mode }
    @Synchronized fun mode(loader: ClassLoader?): Mode = modes[loader] ?: Mode.COOPERATIVE
    @Synchronized internal fun release(loader: ClassLoader) { modes.remove(loader) }

    @Volatile private var features: Set<String> = emptySet()
    internal fun bind(bridge: Class<*>) {
        val method = bridge.methods.firstOrNull { it.name == "capabilitiesV1" && it.parameterCount == 0 }
        features = java.util.Collections.unmodifiableSet((method?.invoke(null) as? Array<*>)
            .orEmpty().filterIsInstance<String>().toSet())
    }
    fun capabilities(): Set<String> = features

    fun supports(capability: String) = capability in capabilities()

    internal fun check(entries: List<AdviceEntry>): Boolean {
        val strict = entries.any { mode(it.classLoader?.get()) == Mode.STRICT }
        val modern = entries.any { it.sourceKind.startsWith("operation") || it.sharesInvocation || it.ordering != null || it.siteSpec?.selection != null }
        if (strict || modern) {
            val required = mutableSetOf<String>()
            if (strict || entries.any { it.ordering != null }) required += "continuation-v1"
            if (entries.any { it.sharesInvocation }) required += "share-v1"
            if (entries.any { it.sourceKind == "operation" }) required += "nullable-v1"
            if (CanonicalBridge.shareBridge() != null) {
                val missing = required - capabilities()
                require(missing.isEmpty()) { "Incision Bridge lacks required capabilities: $missing" }
            }
            require(!modern || entries.none { mode(it.classLoader?.get()) == Mode.LEGACY }) {
                "Modern declarations require COOPERATIVE or STRICT mode"
            }
        }
        return strict || modern
    }
}

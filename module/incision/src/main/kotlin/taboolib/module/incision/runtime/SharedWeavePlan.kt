package taboolib.module.incision.runtime

import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.loader.Backend
import taboolib.module.incision.weaver.Scalpel
import taboolib.module.incision.weaver.site.SiteWire
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Per-owner wire format v1. Only JDK data crosses the canonical Bridge. No plugin object,
 * handler, loader or ASM node is stored in the shared table. First live contributor emits
 * the complete plan; all other physical transformers pass their input through unchanged.
 */
internal object SharedWeavePlan {
    private val publisher = Any()
    private val revisions = AtomicLong()
    private val local = ConcurrentHashMap<String, Array<Any?>>()
    private const val VERSION = 0
    private const val CONTRIBUTORS = 1
    private const val WEAVES = 2
    private const val FAILURE = 3
    private const val BACKEND = 4

    @Suppress("UNCHECKED_CAST")
    private fun table(): ConcurrentHashMap<String, Array<Any?>> {
        val bridge = CanonicalBridge.shareBridge() ?: return local
        if (!RuntimeProtocol.supports("site-plan-v1")) return local
        return bridge.getMethod("sharedPlansV1").invoke(null) as ConcurrentHashMap<String, Array<Any?>>
    }

    @Suppress("UNCHECKED_CAST")
    private fun contributions(state: Array<Any?>?) = state?.get(CONTRIBUTORS) as? Map<Any, List<Array<Any?>>> ?: emptyMap()

    fun describe(owner: String): String {
        val state = table()[owner] ?: return "plan=none"
        val parts = contributions(state)
        return "plan=${state[VERSION]} backend=${state[BACKEND]} publishers=${parts.size} weaves=${state[WEAVES]} " +
            parts.values.flatten().joinToString { "${it[3]}:${it[4]}@${it[5]}" }
    }

    private fun encode(specs: List<Scalpel.AdviceTargetSpec>, entries: List<AdviceEntry>): List<Array<Any?>> {
        val byTarget = entries.groupBy { it.target }.values.toList()
        return specs.flatMapIndexed { index, spec ->
            val sites = spec.sites.associateBy { it.adviceId }
            byTarget[index].map { e ->
                arrayOf<Any?>(spec.target.name, spec.target.descriptor, e.kind.name, e.pluginName, e.id, e.priority,
                    e.ordering?.before?.toTypedArray(), e.ordering?.after?.toTypedArray(), e.sharesInvocation,
                    sites[e.id]?.let(SiteWire::encode), e.sourceKind)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun decode(owner: String, parts: Map<Any, List<Array<Any?>>>): List<Scalpel.AdviceTargetSpec> {
        val groups = parts.values.flatten().groupBy { MethodCoordinate(owner, it[0] as String, it[1] as String) }
        return groups.map { (target, rows) ->
            val entries = rows.map { row ->
                val site = (row[9] as? Map<String, Any?>)?.let(SiteWire::decode)
                AdviceEntry(row[4] as String, AdviceKind.valueOf(row[2] as String), target, row[5] as Int,
                    handler = { error("Plan metadata is not executable") }, pluginName = row[3] as String,
                    sourceKind = row[10] as String, siteSpec = site).also {
                    AdviceOrdering.declare(it, (row[6] as? Array<String>).orEmpty().toSet(), (row[7] as? Array<String>).orEmpty().toSet())
                }
            }
            val ordered = AdviceOrdering.sort(entries)
            if (parts.size > 1) {
                taboolib.module.incision.diagnostic.ConflictAnalyzer.validate(ordered, strict = false)
                require(ordered.count { it.kind == AdviceKind.EXCISE } <= 1) { "Multiple exclusive owners for $target" }
                val ids = ordered.mapNotNull { it.siteSpec?.adviceId }
                require(ids.distinct().size == ids.size) { "Ambiguous cross-runtime Site id for $target: $ids" }
            }
            Scalpel.AdviceTargetSpec(target, ordered.map { it.kind }.toSet(), ordered.mapNotNull { it.siteSpec }).also { spec ->
                spec.sharesInvocation = rows.any { it[8] == true }
            }
        }
    }

    /** Updates are serialized on the JDK table. JVM callbacks only read volatile map entries. */
    fun install(owner: String, specs: List<Scalpel.AdviceTargetSpec>, entries: List<AdviceEntry>, backend: Backend): Backend.Installation {
        val registry = table()
        if (!backend.available()) return Backend.Installation(Backend.InstallStatus.UNAVAILABLE, reason = "${backend.name} unavailable")
        val wire = encode(specs, entries)
        synchronized(registry) {
            val previous = registry[owner]
            val parts = LinkedHashMap(contributions(previous))
            require(previous == null || previous[BACKEND] == backend.name) { "Conflicting physical backend for $owner" }
            parts[publisher] = wire
            val compiled = decode(owner, parts)
            val failure = AtomicReference<String?>()
            val state = arrayOf<Any?>(revisions.updateAndGet { maxOf(it, previous?.get(VERSION) as? Long ?: 0L) + 1L }, parts,
                previous?.get(WEAVES) ?: AtomicLong(), failure, backend.name)
            registry[owner] = state
            var cached = state
            var weaver = Scalpel(targetsByOwner = mapOf(owner to compiled))
            val install = try {
                backend.install(owner) { bytes ->
                    val active = registry[owner]
                    if (active == null || contributions(active).keys.firstOrNull() !== publisher) bytes else try {
                        val current = synchronized(wire) {
                            if (cached !== active) {
                                weaver = Scalpel(targetsByOwner = mapOf(owner to decode(owner, contributions(active))))
                                cached = active
                            }
                            weaver
                        }
                        // Respect the effective input from earlier non-Incision transformers on every retransform.
                        current.weave(bytes).also { (active[WEAVES] as AtomicLong).incrementAndGet() }
                    } catch (t: Throwable) {
                        @Suppress("UNCHECKED_CAST")
                        (active[FAILURE] as AtomicReference<String?>).set(t.toString())
                        throw t
                    }
                }
            } catch (t: Throwable) {
                restore(registry, owner, previous)
                throw t
            }
            val token = install.token
            if (token == null || failure.get() != null || install.status !in setOf(Backend.InstallStatus.INSTALLED, Backend.InstallStatus.PENDING_LOAD)) {
                token?.remove()
                restore(registry, owner, previous)
                if (previous != null) backend.retransform(owner.replace('/', '.'))
                return Backend.Installation(Backend.InstallStatus.FAILED_ROLLED_BACK, reason = failure.get() ?: install.reason)
            }
            return install.copy(token = object : Backend.BackendToken {
                override fun remove() = synchronized(registry) release@{
                    val active = registry[owner] ?: return@release
                    val remaining = LinkedHashMap(contributions(active))
                    if (remaining[publisher] !== wire) return@release
                    remaining.remove(publisher)
                    if (remaining.isEmpty()) registry.remove(owner) else registry[owner] = active.clone().also {
                        it[VERSION] = (active[VERSION] as Long) + 1
                        it[CONTRIBUTORS] = remaining
                        it[FAILURE] = AtomicReference<String?>()
                    }
                    token.remove()
                }
            })
        }
    }

    private fun restore(table: ConcurrentHashMap<String, Array<Any?>>, owner: String, old: Array<Any?>?) {
        if (old == null) table.remove(owner) else table[owner] = old
    }
}

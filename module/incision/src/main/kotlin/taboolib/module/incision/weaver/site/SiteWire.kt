package taboolib.module.incision.weaver.site

import org.objectweb.asm.Type
import taboolib.module.incision.annotation.MatchGroup
import taboolib.module.incision.annotation.MatchMode
import taboolib.module.incision.annotation.PatternMode
import taboolib.module.incision.annotation.Trim
import taboolib.module.incision.api.Anchor
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.api.Shift
import taboolib.module.incision.runtime.AdviceKind
import taboolib.module.incision.weaver.site.pattern.InsnStep
import taboolib.module.incision.weaver.site.pattern.SitePattern

/** 共享计划用值传输，不传插件类、ASM Type、注解实例或 Kotlin Pair。 */
internal object SiteWire {
    fun encode(site: SiteSpec): Map<String, Any?> = with(site) {
        mapOf(
            "version" to 1, "anchor" to anchor.name, "owner" to ownerPattern, "name" to namePattern,
            "desc" to descPattern, "match" to matchMode.name, "shift" to shift.name, "ordinal" to ordinal,
            "min" to minMatches, "max" to maxMatches, "kind" to kind.name, "offset" to offset,
            "target" to listOf(target.owner, target.name, target.descriptor), "pattern" to encodePattern(pattern),
            "trim" to trimKind?.name, "index" to trimIndex, "arg" to trimArgDescriptor, "ret" to trimReturnDescriptor,
            "consumed" to bypassConsumedDescs, "result" to bypassReturnDescriptor, "temp" to bypassTempSlot,
            "id" to adviceId, "host" to hostMethodDescriptor, "static" to hostIsStatic,
            "selection" to selection?.let { s ->
                mapOf("bounds" to s.bounds?.let { listOf(encode(it.first), encode(it.second)) },
                    "locals" to s.locals.map { listOf(it.slot, it.type.descriptor, it.ordinal, it.name, it.writable) },
                    "group" to s.group?.let { listOf(it.value, it.min, it.max) }, "constant" to s.constant)
            },
        )
    }

    fun decode(data: Map<String, Any?>): SiteSpec {
        require(data["version"] == 1) { "Unsupported Site wire version: ${data["version"]}" }
        fun text(key: String) = data.getValue(key) as String
        fun int(key: String) = data.getValue(key) as Int
        val t = data.getValue("target") as List<*>
        return SiteSpec(
            Anchor.valueOf(text("anchor")), text("owner"), text("name"), text("desc"), MatchMode.valueOf(text("match")),
            Shift.valueOf(text("shift")), int("ordinal"), int("min"), int("max"), AdviceKind.valueOf(text("kind")),
            MethodCoordinate(t[0] as String, t[1] as String, t[2] as String), int("offset"),
            decodePattern(data.getValue("pattern") as List<*>?), (data.getValue("trim") as String?)?.let(Trim.Kind::valueOf),
            int("index"), text("arg"), text("ret"), text("consumed"), text("result"), int("temp"),
            text("id"), text("host"), data.getValue("static") as Boolean,
        ).select((data.getValue("selection") as Map<*, *>?)?.let(::decodeSelection))
    }

    @Suppress("UNCHECKED_CAST")
    private fun decodeSelection(s: Map<*, *>): SiteSelection {
        require(s.keys.containsAll(listOf("bounds", "locals", "group", "constant"))) { "Incomplete Site selection" }
        val bounds = (s["bounds"] as List<*>?)?.map {
            val raw = it as Map<String, Any?>
            require(raw["selection"] == null) { "Nested slice boundary" }
            decode(raw)
        }
        require(bounds == null || bounds.size == 2) { "A slice requires two boundaries" }
        val group = s["group"] as List<*>?
        val constant = s["constant"]
        require(constant == null || constant is String || constant is Int || constant is Long || constant is Float || constant is Double)
        return SiteSelection(bounds?.let { it[0] to it[1] }, (s["locals"] as List<*>).map { raw ->
            val v = raw as List<*>
            LocalSlot(v[0] as Int, Type.getType(v[1] as String), v[2] as Int, v[3] as String, v[4] as Boolean)
        }, group?.let { MatchGroup(it[0] as String, it[1] as Int, it[2] as Int) }, constant)
    }

    private fun encodePattern(p: SitePattern?): List<*>? = when (p) {
        null -> null
        is SitePattern.MethodCall -> listOf("method", p.owner, p.name, p.desc)
        is SitePattern.FieldAccess -> listOf("field", p.owner, p.name, p.desc)
        is SitePattern.TypeAlloc -> listOf("new", p.internalName)
        is SitePattern.Anywhere -> listOf("any", p.anchor.name)
        is SitePattern.OpcodeSeq -> listOf("seq", p.mode.name, p.steps.map {
            listOf(it.opcode, it.ownerFilter, it.nameFilter, it.descFilter, it.cstFilter, it.repeat)
        })
    }

    private fun decodePattern(p: List<*>?): SitePattern? {
        if (p == null) return null
        return when (p[0]) {
            "method" -> SitePattern.MethodCall(p[1] as String, p[2] as String, p[3] as String)
            "field" -> SitePattern.FieldAccess(p[1] as String, p[2] as String, p[3] as String)
            "new" -> SitePattern.TypeAlloc(p[1] as String)
            "any" -> SitePattern.Anywhere(Anchor.valueOf(p[1] as String))
            "seq" -> SitePattern.OpcodeSeq((p[2] as List<*>).map { raw ->
                val v = raw as List<*>
                InsnStep(v[0] as Int, v[1] as String, v[2] as String, v[3] as String, v[4] as String, v[5] as Int)
            }, PatternMode.valueOf(p[1] as String))
            else -> error("Unknown Site pattern ${p[0]}")
        }
    }
}

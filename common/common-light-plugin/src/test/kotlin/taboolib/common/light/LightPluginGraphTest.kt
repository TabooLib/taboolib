package taboolib.common.light

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import taboolib.common.light.LightPluginGraph.normalizeKey
import java.io.File

class LightPluginGraphTest {

    private fun desc(id: String, depends: List<String> = emptyList(), softDepends: List<String> = emptyList()) =
        LightPluginDescriptor(id = id, depends = depends, softDepends = softDepends)

    private fun order(
        vararg descriptors: LightPluginDescriptor,
        loaded: Set<String> = emptySet(),
        natives: Set<String> = emptySet(),
        errors: MutableList<LightPluginResult> = ArrayList(),
    ): List<String> {
        val pending = descriptors.associateTo(LinkedHashMap()) { normalizeKey(it.id) to (File("${it.id}.jar") to it) }
        return LightPluginGraph.topologicalOrder(pending, loaded, { normalizeKey(it) in natives }, errors).map { it.second.id }
    }

    @Test
    fun `normalizeKey trims and lowercases`() {
        assertEquals("shop", normalizeKey("  ShOp "))
    }

    @Test
    fun `orders by hard and present soft dependencies`() {
        val errors = ArrayList<LightPluginResult>()
        val ordered = order(
            desc("addon", softDepends = listOf("c", "ghost")),
            desc("c", depends = listOf("B")),
            desc("b", depends = listOf("a")),
            desc("a"),
            errors = errors,
        )

        assertEquals(listOf("a", "b", "c", "addon"), ordered)
        assertTrue(errors.isEmpty(), errors.toString())
    }

    @Test
    fun `already loaded and native plugins satisfy hard dependencies`() {
        val errors = ArrayList<LightPluginResult>()
        val ordered = order(desc("x", depends = listOf("Loaded", "Vault")), loaded = setOf("loaded"), natives = setOf("vault"), errors = errors)

        assertEquals(listOf("x"), ordered)
        assertTrue(errors.isEmpty(), errors.toString())
    }

    @Test
    fun `missing cyclic and transitively broken plugins are reported and skipped`() {
        val errors = ArrayList<LightPluginResult>()
        val ordered = order(
            desc("orphan", depends = listOf("ghost")),
            desc("c1", depends = listOf("c2")),
            desc("c2", depends = listOf("c1")),
            desc("victim", depends = listOf("orphan")),
            desc("ok"),
            errors = errors,
        )

        assertEquals(listOf("ok"), ordered)
        val byId = errors.associateBy { it.id }
        assertEquals(setOf("orphan", "c1", "c2", "victim"), byId.keys)
        assertTrue(errors.none { it.success })
        assertTrue(byId.getValue("orphan").message.contains("missing required plugin(s): ghost"), byId.getValue("orphan").message)
        assertTrue(byId.getValue("c1").message.contains("cyclic"), byId.getValue("c1").message)
        assertTrue(byId.getValue("victim").message.contains("cyclic or unsatisfied"), byId.getValue("victim").message)
    }
}

package taboolib.module.configuration

import com.electronwill.nightconfig.core.conversion.Converter
import com.electronwill.nightconfig.core.conversion.ObjectConverter
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.io.File
import java.util.UUID

class ObjectConverterSafetyTest {

    object SampleObject {
        var name: String = "hello"
        var count: Int = 1
    }

    class ClassWithCompanion {
        var name: String = "hello"

        companion object {
            const val TAG = "tag"
        }
    }

    class Outer {
        var name: String = "outer"
        var child: Inner? = null

        inner class Inner(var label: String = "inner") {
            fun parentName(): String = this@Outer.name
        }
    }

    class SelfRef(var name: String = "root") {
        var self: SelfRef? = this
    }

    class NodeA(var name: String = "a") {
        var b: NodeB? = null
    }

    class NodeB(var name: String = "b") {
        var a: NodeA? = null
    }

    class SharedLeaf(var value: String = "shared")

    class DagHolder(
        var first: SharedLeaf = SharedLeaf("shared"),
        var second: SharedLeaf = first,
    )

    class DeepNode(var depth: Int, var next: DeepNode? = null)

    enum class Mode { FAST, SAFE }

    class DynamicHolder(
        var map: Any = linkedMapOf("a" to 1, "b" to 2),
        var id: Any = UUID.fromString("11111111-1111-1111-1111-111111111111"),
        var mixed: List<Any> = listOf(
            "text",
            linkedMapOf("k" to "v"),
            UUID.fromString("22222222-2222-2222-2222-222222222222"),
            SharedLeaf("leaf"),
            Mode.FAST,
        ),
    )

    class CyclicCollectionsHolder {
        val list: MutableList<Any> = ArrayList()
        val map: MutableMap<String, Any> = LinkedHashMap()

        init {
            list.add("ok")
            list.add(list)
            map["ok"] = 1
            map["self"] = map
            map["viaList"] = mutableListOf<Any>(map)
        }
    }

    class FallbackNode(val name: String) {
        val self: FallbackNode = this
    }

    class FallbackNodeHolder(val node: FallbackNode)

    class FallbackNodeConverter(private val prefix: String) : Converter<FallbackNode, String> {
        override fun convertToField(value: String): FallbackNode = FallbackNode(value.removePrefix(prefix))
        override fun convertFromField(value: FallbackNode): String = "$prefix${value.name}"
    }

    @Test
    fun testObjectAndCompanionStaticFieldFiltering() {
        val objSection = Configuration.serialize(SampleObject)
        assertTrue(objSection.getKeys(false).isEmpty(), "Instance serialization must skip static fields")

        val clsConfig = Configuration.empty()
        ObjectConverter().toConfig(SampleObject::class.java, (clsConfig as ConfigSection).root)
        assertEquals("hello", clsConfig.getString("name"))
        assertEquals(1, clsConfig.getInt("count"))

        val withCompanion = Configuration.serialize(ClassWithCompanion())
        assertEquals("hello", withCompanion.getString("name"))
        assertFalse(withCompanion.contains("Companion"), "Instance serialization must skip Companion static field")
    }

    @Test
    fun testInnerClassSyntheticFieldSkipped() {
        val outer = Outer()
        outer.child = outer.Inner("child-label")
        assertTrue(Outer.Inner::class.java.declaredFields.any { it.isSynthetic && it.name == "this\$0" })

        val section = Configuration.serialize(outer)
        assertEquals("outer", section.getString("name"))
        assertEquals("child-label", section.getString("child.label"))
        assertFalse(section.contains("child.this\$0"))
    }

    @Test
    fun testCyclesSkippedAndDagPreserved() {
        val selfSection = Configuration.serialize(SelfRef("root"))
        assertEquals("root", selfSection.getString("name"))
        assertFalse(selfSection.contains("self"))

        val a = NodeA("a")
        val b = NodeB("b")
        a.b = b
        b.a = a
        val mutual = Configuration.serialize(a)
        assertEquals("a", mutual.getString("name"))
        assertEquals("b", mutual.getString("b.name"))
        assertFalse(mutual.contains("b.a"))

        val dag = Configuration.serialize(DagHolder())
        assertEquals("shared", dag.getString("first.value"))
        assertEquals("shared", dag.getString("second.value"))
    }

    @Test
    fun testMaxDepthThrowsClearError() {
        var head = DeepNode(0)
        val root = head
        for (i in 1..80) {
            val next = DeepNode(i)
            head.next = next
            head = next
        }
        val ex = assertThrows(IllegalStateException::class.java) {
            Configuration.serialize(root)
        }
        assertTrue(ex.message!!.contains("maximum nesting depth"), "Unexpected message: ${ex.message}")
        assertTrue(ex.message!!.contains(DeepNode::class.java.name), "Expected class name in message: ${ex.message}")
    }

    @Test
    fun testRuntimeMapUuidAndMixedCollectionSerialization() {
        val section = Configuration.serialize(DynamicHolder())
        assertEquals(1, section.getInt("map.a"))
        assertEquals(2, section.getInt("map.b"))
        assertFalse(section.contains("map.serialVersionUID"))
        assertEquals("11111111-1111-1111-1111-111111111111", section.getString("id"))

        val mixed = section.getList("mixed")!!
        assertEquals(5, mixed.size)
        assertEquals("text", mixed[0])
        assertEquals("v", (mixed[1] as Map<*, *>)["k"])
        assertEquals("22222222-2222-2222-2222-222222222222", mixed[2])
        assertEquals("leaf", (mixed[3] as Map<*, *>)["value"])
        assertEquals("FAST", mixed[4])
    }

    @Test
    fun testCyclicMapAndCollectionDoNotOverflow() {
        val section = Configuration.serialize(CyclicCollectionsHolder())
        assertEquals(listOf("ok"), section.getList("list"))
        assertEquals(1, section.getInt("map.ok"))
        assertFalse(section.contains("map.self"))
    }

    @Test
    fun testConverterRegistryFallbackVisibleInsideContextWithoutBreakingIsolation() {
        val ctxA = PluginContext("OC-A", "1.0.0", File("."), null, javaClass.classLoader, Any())
        val ctxB = PluginContext("OC-B", "1.0.0", File("."), null, javaClass.classLoader, Any())
        try {
            ConverterRegistry.register(FallbackNode::class.java, FallbackNodeConverter("fb:"))
            ScopedContext.runWith(ctxA) {
                ConverterRegistry.register(FallbackNode::class.java, FallbackNodeConverter("a:"))
            }

            val inA = ScopedContext.callWith(ctxA) {
                Configuration.serialize(FallbackNodeHolder(FallbackNode("x")))
            }
            assertEquals("a:x", inA.getString("node"))

            val inB = ScopedContext.callWith(ctxB) {
                Configuration.serialize(FallbackNodeHolder(FallbackNode("y")))
            }
            assertEquals("fb:y", inB.getString("node"))
        } finally {
            ctxA.close()
            ctxB.close()
        }
    }
}

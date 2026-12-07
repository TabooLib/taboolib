package taboolib.verification.common.inject

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.tabooproject.reflex.ClassField
import org.tabooproject.reflex.ClassMethod
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.inject.ClassVisitor
import taboolib.common.inject.ClassVisitorHandler
import taboolib.verification.common.CommonSandbox
import taboolib.verification.common.WithCommonSandbox

@WithCommonSandbox
class ClassVisitorMatrixSpec {

    @Test
    fun `targeted visitors hit exact indexed classes in priority order while ignoring unrelated classes`(sandbox: CommonSandbox) {
        val plugin = sandbox.createPlugin("cv-matrix") {
            addEmptyClass("com/matrix/Alpha", classAnnos = listOf("Lcom/matrix/TagA;"))
            addEmptyClass("com/matrix/Beta", fieldAnnos = listOf("Lcom/matrix/FieldB;"), methodAnnos = listOf("Lcom/matrix/MethodB;"))
            addEmptyClass("com/matrix/Sub", interfaces = listOf("com/matrix/Service"))
            for (i in 1..15) addEmptyClass("com/matrix/Noise_$i")
        }

        val order = ArrayList<String>()
        ClassVisitorHandler.register(object : ClassVisitor(10) {
            override fun getLifeCycle() = LifeCycle.ENABLE
            override fun targetClassAnnotations() = setOf("com.matrix.TagA")
            override fun visitStart(clazz: ReflexClass) { order += "p10:${clazz.name}" }
        }, plugin.ctx)
        ClassVisitorHandler.register(object : ClassVisitor(-5) {
            override fun getLifeCycle() = LifeCycle.ENABLE
            override fun targetClassAnnotations() = setOf("com.matrix.TagA")
            override fun visitStart(clazz: ReflexClass) { order += "p-5:${clazz.name}" }
        }, plugin.ctx)
        ClassVisitorHandler.register(object : ClassVisitor(0) {
            override fun getLifeCycle() = LifeCycle.ENABLE
            override fun targetFieldAnnotations() = setOf("com.matrix.FieldB")
            override fun visit(field: ClassField, owner: ReflexClass) { order += "field:${owner.name}#${field.name}" }
        }, plugin.ctx)
        ClassVisitorHandler.register(object : ClassVisitor(0) {
            override fun getLifeCycle() = LifeCycle.ENABLE
            override fun targetMethodAnnotations() = setOf("com.matrix.MethodB")
            override fun visit(method: ClassMethod, owner: ReflexClass) { order += "method:${owner.name}#${method.name}" }
        }, plugin.ctx)
        ClassVisitorHandler.register(object : ClassVisitor(0) {
            override fun getLifeCycle() = LifeCycle.ENABLE
            override fun targetSuperTypes() = setOf("com.matrix.Service")
            override fun visitStart(clazz: ReflexClass) { order += "sub:${clazz.name}" }
        }, plugin.ctx)

        ClassVisitorHandler.injectAll(LifeCycle.ENABLE, plugin.ctx)

        assertEquals(
            listOf(
                "p-5:com.matrix.Alpha",
                "field:com.matrix.Beta#sampleField",
                "method:com.matrix.Beta#sampleMethod",
                "sub:com.matrix.Sub",
                "p10:com.matrix.Alpha",
            ),
            order,
        )
    }

    @Test
    fun `Ghost annotation skips all visitors completely`(sandbox: CommonSandbox) {
        val plugin = sandbox.createPlugin("cv-ghost") {
            addEmptyClass(
                "com/ghost/Hidden",
                classAnnos = listOf("Lcom/ghost/Marker;", "Ltaboolib/common/platform/Ghost;"),
            )
            addEmptyClass("com/ghost/Visible", classAnnos = listOf("Lcom/ghost/Marker;"))
        }

        val seen = ArrayList<String>()
        ClassVisitorHandler.register(object : ClassVisitor(0) {
            override fun getLifeCycle() = LifeCycle.ENABLE
            override fun targetClassAnnotations() = setOf("com.ghost.Marker")
            override fun visitStart(clazz: ReflexClass) { seen += clazz.name!! }
        }, plugin.ctx)

        ClassVisitorHandler.injectAll(LifeCycle.ENABLE, plugin.ctx)
        assertEquals(listOf("com.ghost.Visible"), seen)
    }

    @Test
    fun `two plugins keep independent ClassVisitor registries and class indexes`(sandbox: CommonSandbox) {
        val p1 = sandbox.createPlugin("p1") {
            addEmptyClass("com/iso/OnlyInP1", classAnnos = listOf("Lcom/iso/SharedTag;"))
        }
        val p2 = sandbox.createPlugin("p2") {
            addEmptyClass("com/iso/OnlyInP2", classAnnos = listOf("Lcom/iso/SharedTag;"))
        }

        val seen1 = ArrayList<String>()
        val seen2 = ArrayList<String>()
        ClassVisitorHandler.register(object : ClassVisitor(0) {
            override fun getLifeCycle() = LifeCycle.ENABLE
            override fun targetClassAnnotations() = setOf("com.iso.SharedTag")
            override fun visitStart(clazz: ReflexClass) { seen1 += clazz.name!! }
        }, p1.ctx)
        ClassVisitorHandler.register(object : ClassVisitor(0) {
            override fun getLifeCycle() = LifeCycle.ENABLE
            override fun targetClassAnnotations() = setOf("com.iso.SharedTag")
            override fun visitStart(clazz: ReflexClass) { seen2 += clazz.name!! }
        }, p2.ctx)

        ClassVisitorHandler.injectAll(LifeCycle.ENABLE, p1.ctx)
        ClassVisitorHandler.injectAll(LifeCycle.ENABLE, p2.ctx)

        assertEquals(listOf("com.iso.OnlyInP1"), seen1)
        assertEquals(listOf("com.iso.OnlyInP2"), seen2)
        assertTrue(ClassVisitorHandler.getPluginIndex(p1.ctx).contains("com.iso.OnlyInP1"))
        assertTrue(!ClassVisitorHandler.getPluginIndex(p1.ctx).contains("com.iso.OnlyInP2"))
    }
}

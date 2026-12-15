package compat

import taboolib.module.incision.annotation.*
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.dsl.Scalpel
import taboolib.module.incision.dsl.ScalpelBuilder
import taboolib.module.incision.gate.*

@Surgeon(priority = 42)
object KotlinClient {
    private const val TARGET = "compat/Subject.value()I"

    @Lead(pointcut = Pointcut(allOf = [Selector(SelectorKind.METHOD, "compat/Subject", "value", "()I")]))
    fun before() = Unit

    @JvmStatic
    fun main(args: Array<String>) {
        check(javaClass.getAnnotation(Surgeon::class.java).priority == 42)
        val annotation = javaClass.getMethod("before").getAnnotation(Lead::class.java)
        check(annotation.scope.isEmpty() && annotation.pointcut.allOf.single().descriptor == "()I")
        // Exercises copy$default in a previously compiled Kotlin consumer.
        check(MethodCoordinate("compat/Subject", "old", "()I").copy(name = "value").signature == TARGET)
        var built = false
        val declaration: ScalpelBuilder.() -> Unit = {
            priority(42)
            lead("compat/Subject#value()I") { before() } where { it.self != null }
            on("compat/Subject#value()I") {
                trail { before() }
                splice { it.resume.proceed() }
            }
            built = true
        }
        Scalpel.deferred(declaration)
        // The constructor is internal. Exercise the receiver without installing an agent.
        ScalpelBuilder::class.java.getDeclaredConstructor().newInstance().declaration()
        check(built)
        val handler = object : AdviceProxy {
            override val incisionId = "kt"
            override val kind = "SPLICE"
            override val priority = 42
            override val pluginName = "old-kotlin"
            override fun classLoader() = javaClass.classLoader
            override fun invoke(targetSignature: String, self: Any?, args: Array<Any?>) = args.single()
        }
        val gate: IncisionGateApi = DefaultIncisionGate(2)
        val token = gate.register(TARGET, handler)
        check(gate.dispatch(TARGET, this, arrayOf(42)) == 42)
        check(gate.unregister(token))
    }
}

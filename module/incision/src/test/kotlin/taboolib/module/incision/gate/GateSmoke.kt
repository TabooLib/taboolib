package taboolib.module.incision.gate

import java.io.File
import java.net.URL
import java.net.URLClassLoader

/** 与 JUnit 共用一份断言；只依赖 JDK、Kotlin 和实际的 Incision 类。 */
object GateSmoke {
    private const val target = "example/Subject#value()Ljava/lang/Object;"

    @JvmStatic
    fun main(args: Array<String>) {
        verify()
        println("PASS Gate: registration, replacement, isolated callbacks, token round-trip, unload")
    }

    private class Handler(override val pluginName: String, val loader: ClassLoader, val value: Any) : AdviceProxy {
        override val incisionId = "shared-id"
        override val kind = "SPLICE"
        override val priority = 10
        override fun classLoader() = loader
        override fun invoke(targetSignature: String, self: Any?, args: Array<Any?>): Any {
            check(targetSignature == target && self === args[0])
            return value
        }
    }

    fun verify() {
        val local = DefaultIncisionGate(2)
        val loader = javaClass.classLoader
        val old = local.register(target, Handler("A", loader, 1))
        val current = local.register(target, Handler("A", loader, 2))
        val other = local.register(target, Handler("B", loader, 3))
        check(!local.unregister(old))
        check(local.listByPlugin("A") == listOf("shared-id"))
        check(local.unregister(other) && !local.unregister(other))
        check(local.dispatch(target, null, arrayOf(null)) == 2)
        check(local.unregister(current))

        val classes = DefaultIncisionGate::class.java.protectionDomain.codeSource.location
        verifyRemote(classes, false)
        System.getenv("INCISION_BASELINE_CLASSES")?.let {
            verifyRemote(File(it).toURI().toURL(), true)
            println("PASS new caller -> baseline Gate: $it")
        }
    }

    private fun verifyRemote(classes: URL, legacy: Boolean) {
        val prefix = DefaultIncisionGate::class.java.name.substringBeforeLast('.') + "."
        val isolated = object : URLClassLoader(arrayOf(classes), javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (!name.startsWith(prefix)) return super.loadClass(name, resolve)
                synchronized(getClassLoadingLock(name)) {
                    val type = findLoadedClass(name) ?: findClass(name)
                    if (resolve) resolveClass(type)
                    return type
                }
            }
        }
        isolated.use {
            val raw = it.loadClass(DefaultIncisionGate::class.java.name).getConstructor(Int::class.javaPrimitiveType).newInstance(2)
            check(raw !is IncisionGateApi)
            val gate = GateAdapter.wrap(raw)
            check(gate.apiVersion() == 2)
            var transformed = false
            gate.ensureImplanted(target, object : BytecodeWeaverProxy {
                override fun ownerClass() = "example/Subject"
                override fun transform(internalName: String, bytes: ByteArray): ByteArray? {
                    transformed = internalName == ownerClass()
                    return null
                }
            })
            check(transformed)
            val payload = Any()
            val token = gate.register(target, Handler("A", javaClass.classLoader, payload))
            check(token.pluginName == "A" && token.incisionId == "shared-id" && token.targetSignature == target)
            check(gate.dispatch(target, payload, arrayOf(payload)) === payload)
            check(gate.unregister(token) && !gate.unregister(token))
            if (!legacy) {
                val first = gate.register(target, Handler("A", javaClass.classLoader, 1))
                val second = gate.register(target, Handler("A", isolated, 2))
                check(gate.listByPlugin("A").size == 2)
                check(gate.healByClassLoader(isolated) == 1)
                check(!gate.unregister(second))
                check(gate.dispatch(target, null, arrayOf(null)) == 1)
                check(gate.unregister(first))
            }
        }
    }
}

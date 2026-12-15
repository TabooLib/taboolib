package taboolib.module.incision.standalone

import io.izzel.incision.bridge.IncisionBridge
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.gate.GateSmoke
import taboolib.module.incision.loader.Backend
import taboolib.module.incision.loader.InstrumentationBackend
import taboolib.module.incision.loader.JvmtiBackend
import taboolib.module.incision.remap.NoopResolver
import taboolib.module.incision.runtime.AdviceEntry
import taboolib.module.incision.runtime.AdviceKind
import taboolib.module.incision.runtime.TheatreDispatcher
import taboolib.module.incision.weaver.Scalpel
import java.io.File
import java.net.URLClassLoader
import kotlin.system.exitProcess
import kotlin.system.measureNanoTime

class StandaloneSubject {
    var calls = 0
    fun calculate(value: Int): Int {
        calls++
        return value + 1
    }
    fun calculate(value: String) = value.length
}

/** Loaded inside each plugin's own copy of Incision. Only JDK objects cross the boundary. */
object StandalonePlugin {
    @JvmStatic fun install(owner: String, index: Int, trace: MutableList<Int>) {
        val target = MethodCoordinate(owner, "calculate", "(I)I")
        val dispatcher = TheatreDispatcher::class.java
        IncisionBridge.registerLocalDispatcher(dispatcher)
        IncisionBridge.registerLocalTarget(dispatcher, target.signature)
        TheatreDispatcher.register(AdviceEntry("same-id", AdviceKind.LEAD, target, listOf(20, 30, 10)[index], {
            trace.add(index)
            Unit
        }, pluginName = "standalone-$index"))
    }
}

object Standalone {
    private val suites = listOf("weave", "loaders", "compat", "perf")
    private val jar = File(Standalone::class.java.protectionDomain.codeSource.location.toURI())
    private val target = MethodCoordinate(StandaloneSubject::class.java.name.replace('.', '/'), "calculate", "(I)I")

    @JvmStatic fun main(args: Array<String>) {
        val usage = "--suite all|weave,loaders,compat,perf --backend jvmti|instrumentation"
        if (args.contentEquals(arrayOf("--help"))) return println(usage)
        require(args.size % 2 == 0) { usage }
        val flags = args.toList().chunked(2).associate { it[0] to it[1] }
        require(flags.size * 2 == args.size && flags.keys.all { it == "--suite" || it == "--backend" }) { usage }
        val selected = when (val choice = flags["--suite"] ?: "all") {
            "all" -> suites
            else -> choice.split(',').distinct().also { names -> require(names.all { it in suites }) { usage } }
        }
        val backend = when (flags["--backend"] ?: "jvmti") {
            "jvmti" -> JvmtiBackend
            "instrumentation" -> {
                if (!java.lang.Boolean.getBoolean("incision.standalone.agent")) {
                    val java = File(System.getProperty("java.home"), "bin/java")
                    val process = ProcessBuilder(java.path, "-javaagent:${jar.absolutePath}", "-Dincision.standalone.agent=true",
                        "-jar", jar.absolutePath, *args).inheritIO().start()
                    exitProcess(process.waitFor())
                }
                InstrumentationBackend
            }
            else -> error(usage)
        }
        check(backend.available()) { "${backend.name} unavailable; no backend fallback" }
        try {
            for (suite in selected) {
                when (suite) {
                    "loaders" -> loaders(backend)
                    "compat" -> { GateSmoke.verify(); probe(backend, false) }
                    else -> probe(backend, suite == "perf")
                }
                println("PASS backend=${backend.name} suite=$suite installed + restored")
            }
        } finally {
            if (backend === JvmtiBackend) JvmtiBackend.dispose()
        }
    }

    /** Keep advice registered while restoring, so a no-op removal cannot pass. */
    private fun woven(backend: Backend, run: (Boolean) -> Unit) {
        val name = StandaloneSubject::class.java.name
        check(backend.isClassLoaded(name) == true)
        val spec = Scalpel.AdviceTargetSpec(target, setOf(AdviceKind.LEAD))
        val weaver = Scalpel(NoopResolver, mapOf(target.owner to listOf(spec)), backend === JvmtiBackend)
        val installation = backend.install(name, weaver::weave)
        check(installation.status == Backend.InstallStatus.INSTALLED) { "${backend.name}: $installation" }
        try {
            run(true)
        } finally {
            checkNotNull(installation.token).remove()
            check(backend.retransform(name)) { "restore failed: $name" }
        }
        run(false)
    }

    private fun probe(backend: Backend, perf: Boolean) {
        val subject = StandaloneSubject()
        var hits = 0
        val advice = AdviceEntry("standalone", AdviceKind.LEAD, target, 1, {
            check(it.self === subject && it.args.single() == 41)
            hits++
            Unit
        })
        val dispatcher = TheatreDispatcher::class.java
        IncisionBridge.registerLocalDispatcher(dispatcher)
        IncisionBridge.registerLocalTarget(dispatcher, target.signature)
        try {
            TheatreDispatcher.register(advice)
            check(subject.calculate(41) == 42 && hits == 0)
            woven(backend) { active ->
                val count = if (perf) 50_000 else 1
                if (perf) repeat(5_000) { subject.calculate(41) }
                val startCalls = subject.calls
                val startHits = hits
                val elapsed = measureNanoTime { repeat(count) { check(subject.calculate(41) == 42) } }
                check(subject.calculate("abc") == 3)
                check(subject.calls - startCalls == count)
                check(hits - startHits == if (active) count else 0) { "active=$active hits=${hits - startHits}" }
                if (perf) println("sample active=$active calls=$count ns/op=${elapsed.toDouble() / count}")
            }
        } finally {
            TheatreDispatcher.unregister(advice)
            IncisionBridge.unregisterLocalDispatcher(dispatcher.classLoader)
        }
    }

    private fun loaders(backend: Backend) {
        val subject = StandaloneSubject()
        val trace = mutableListOf<Int>()
        val clients = List(3) {
            object : URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (!name.startsWith("taboolib.module.incision.")) return super.loadClass(name, resolve)
                    synchronized(getClassLoadingLock(name)) {
                        val type = findLoadedClass(name) ?: findClass(name)
                        if (resolve) resolveClass(type)
                        return type
                    }
                }
            }
        }
        val baseline = IncisionBridge.pluginLeaseCount()
        fun release(loader: ClassLoader) {
            IncisionBridge.unregisterLocalDispatcher(loader)
            IncisionBridge.setPluginLease(loader, false)
        }
        fun expect(vararg expected: Int) {
            trace.clear()
            val before = subject.calls
            check(subject.calculate(41) == 42 && subject.calls == before + 1)
            check(trace == expected.toList()) { "expected=${expected.toList()} actual=$trace" }
        }
        try {
            clients.forEachIndexed { index, loader ->
                val plugin = loader.loadClass(StandalonePlugin::class.java.name)
                check(plugin.classLoader === loader)
                plugin.getMethod("install", String::class.java, Int::class.javaPrimitiveType, List::class.java)
                    .invoke(null, target.owner, index, trace)
                IncisionBridge.setPluginLease(loader, true)
            }
            check(IncisionBridge.pluginLeaseCount() == baseline + 3)
            expect()
            woven(backend) { active ->
                if (active) {
                    expect(1, 0, 2)
                    release(clients[0])
                    check(IncisionBridge.pluginLeaseCount() == baseline + 2)
                    expect(1, 2)
                } else expect()
            }
        } finally {
            clients.forEach { release(it); it.close() }
        }
        check(IncisionBridge.pluginLeaseCount() == baseline)
    }
}

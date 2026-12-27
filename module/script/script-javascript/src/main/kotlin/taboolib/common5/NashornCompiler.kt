@file:RuntimeDependencies(
    RuntimeDependency(
        "!org.openjdk.nashorn:nashorn-core:15.4",
        test = "!jdk.nashorn.api.scripting.NashornScriptEngineFactory"
    )
)

package taboolib.common5

import org.openjdk.nashorn.api.scripting.NashornScriptEngineFactory
import taboolib.common.TabooLib
import taboolib.common.env.RuntimeDependencies
import taboolib.common.env.RuntimeDependency
import taboolib.common.runtime.ContextKey
import java.io.Reader
import javax.script.Compilable
import javax.script.CompiledScript
import javax.script.ScriptContext
import javax.script.ScriptEngine
import javax.script.ScriptEngineFactory

private val ENGINE_KEY = ContextKey.of<ScriptEngine>("NashornCompiler.engine")

val scriptEngineFactory: ScriptEngineFactory by lazy {
    try {
        Class.forName("jdk.nashorn.api.scripting.NashornScriptEngineFactory").getDeclaredConstructor().newInstance() as ScriptEngineFactory
    } catch (ex: ClassNotFoundException) {
        NashornScriptEngineFactory()
    }
}

private val fallbackScriptEngine: ScriptEngine by lazy {
    createEngine(null)
}

private fun createEngine(appLoader: ClassLoader?): ScriptEngine {
    if (appLoader != null) {
        try {
            val method = scriptEngineFactory.javaClass.getMethod("getScriptEngine", ClassLoader::class.java)
            return method.invoke(scriptEngineFactory, appLoader) as ScriptEngine
        } catch (_: NoSuchMethodException) {
        }
    }
    return scriptEngineFactory.scriptEngine
}

val scriptEngine: ScriptEngine
    get() {
        val ctx = TabooLib.activeContextOrNull() ?: return fallbackScriptEngine
        return ctx.getOrPut(ENGINE_KEY) {
            val engine = createEngine(ctx.pluginClassLoader)
            ctx.registerCloseableOnce(ENGINE_KEY, AutoCloseable {
                (engine.getBindings(ScriptContext.ENGINE_SCOPE) as? MutableMap<*, *>)?.clear()
                (engine as? AutoCloseable)?.close()
            })
            engine
        }
    }

fun String.compileJS(): CompiledScript? {
    return (scriptEngine as? Compilable)?.compile(this)
}

fun Reader.compileJS(): CompiledScript? {
    return (scriptEngine as? Compilable)?.compile(this)
}

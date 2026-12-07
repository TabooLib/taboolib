package taboolib.module.kether.action.transform

import taboolib.common.TabooLib
import taboolib.common.platform.function.server
import taboolib.common.runtime.ScopedContext
import taboolib.common5.scriptEngineFactory
import taboolib.module.kether.*
import java.util.concurrent.CompletableFuture
import javax.script.Compilable
import javax.script.CompiledScript
import javax.script.ScriptEngine
import javax.script.SimpleBindings

/**
 * @author IzzelAliz
 */
internal class ActionJavaScript(val script: CompiledScript) : ScriptAction<Any?>() {

    override fun run(frame: ScriptFrame): CompletableFuture<Any?> {
        val s = frame.script()
        val ctx = s.ownerContext ?: TabooLib.activeContextOrNull()
        val evalBlock = {
            val bindings: MutableMap<String, Any?> = hashMapOf("sender" to s.sender, "server" to server())
            bindings.putAll(frame.deepVars())
            script.eval(SimpleBindings(bindings))
        }
        val r = try {
            if (ctx != null && !ctx.isClosed) {
                ScopedContext.callWith(ctx) { evalBlock() }
            } else {
                evalBlock()
            }
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: ThreadDeath) {
            throw e
        } catch (e: Throwable) {
            if (TabooLib.activeContextOrNull() != null) {
                e.printKetherErrorMessage()
            } else {
                e.printStackTrace()
            }
            null
        }
        return CompletableFuture.completedFuture(r)
    }

    internal companion object {

        private fun createPluginJsEngine(loader: ClassLoader?): ScriptEngine {
            if (loader != null) {
                val byLoader = runCatching {
                    scriptEngineFactory.javaClass.getMethod("getScriptEngine", ClassLoader::class.java)
                        .invoke(scriptEngineFactory, loader) as? ScriptEngine
                }.getOrNull()
                if (byLoader != null) {
                    return byLoader
                }
                val thread = Thread.currentThread()
                val prevLoader = thread.contextClassLoader
                thread.contextClassLoader = loader
                return try {
                    scriptEngineFactory.scriptEngine
                } finally {
                    thread.contextClassLoader = prevLoader
                }
            }
            return scriptEngineFactory.scriptEngine
        }

        private fun compileScript(source: String): CompiledScript {
            val ctx = TabooLib.activeContextOrNull()
            val engine = if (ctx != null) {
                Kether.stateFor(ctx).getOrCreateJsEngine { createPluginJsEngine(ctx.pluginClassLoader) }
            } else {
                createPluginJsEngine(null)
            }
            val compilable = engine as? Compilable
                ?: error("ScriptEngine ${engine.javaClass.name} does not support compilation (Compilable)")
            return compilable.compile(source)
        }

        @KetherParser(["$", "js", "javascript"])
        fun parser() = scriptParser {
            ActionJavaScript(compileScript(it.nextToken().trimIndent()))
        }
    }
}
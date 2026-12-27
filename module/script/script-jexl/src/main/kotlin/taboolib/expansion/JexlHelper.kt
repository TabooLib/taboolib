@file:RuntimeDependency(
    "!org.apache.commons:commons-jexl3:3.2.1",
    test = "!org.apache.commons.jexl3_3_2_1.JexlEngine",
    relocate = ["!org.apache.commons.jexl3", "!org.apache.commons.jexl3_3_2_1"],
    transitive = false
)

package taboolib.expansion

import taboolib.common.TabooLib
import taboolib.common.env.RuntimeDependency
import taboolib.common.runtime.ContextKey

private val COMPILER_KEY = ContextKey.of<JexlCompiler>("JexlHelper.defaultCompiler")
private val fallbackJexlCompiler: JexlCompiler by lazy { JexlCompiler.new() }

val defaultJexlCompiler: JexlCompiler
    get() {
        val ctx = TabooLib.activeContextOrNull() ?: return fallbackJexlCompiler
        return ctx.getOrPut(COMPILER_KEY) {
            JexlCompiler.new().loader(ctx.pluginClassLoader).also {
                ctx.registerCloseableOnce(COMPILER_KEY, AutoCloseable { ctx.remove(COMPILER_KEY) })
            }
        }
    }

/**
 * 将字符串编译为 JexlScript
 */
fun String.compileToScript(compiler: JexlCompiler = defaultJexlCompiler) = compiler.compileToScript(this)

/**
 * 将字符串编译为 JexlScript
 */
fun String.compileToExpression(compiler: JexlCompiler = defaultJexlCompiler) = compiler.compileToExpression(this)

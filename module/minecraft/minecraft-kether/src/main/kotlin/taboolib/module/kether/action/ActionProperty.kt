@file:Suppress("UNCHECKED_CAST")

package taboolib.module.kether.action

import taboolib.common.platform.function.warning
import taboolib.common.util.t
import taboolib.library.kether.ParsedAction
import taboolib.module.kether.Kether
import taboolib.module.kether.ScriptAction
import taboolib.module.kether.ScriptFrame
import taboolib.module.kether.ScriptProperty
import java.util.concurrent.CompletableFuture

/**
 * TabooLib
 * taboolib.module.kether.action.ActionProperty
 *
 * @author sky
 * @since 2021/7/26 3:03 下午
 */
object ActionProperty {

    private fun supertypeCount(clazz: Class<*>): Int {
        val visited = HashSet<Class<*>>()
        val queue = ArrayDeque<Class<*>>()
        queue.add(clazz)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (visited.add(current)) {
                current.superclass?.let { queue.add(it) }
                current.interfaces.forEach { queue.add(it) }
            }
        }
        return visited.size
    }

    fun getScriptProperty(obj: Any): Collection<ScriptProperty<*>> {
        // 根据继承树祖先总数降序排列，保证子类/子接口严格优先于父类/父接口且满足 TimSort 严格弱序契约
        val matched = Kether.registeredScriptProperty.entries
            .filter { it.key.isInstance(obj) }
            .map { it.key to it.value.values }
        if (matched.size <= 1) {
            return matched.flatMap { it.second }
        }
        return matched.sortedWith(
            compareBy<Pair<Class<*>, MutableCollection<ScriptProperty<*>>>>(
                { -supertypeCount(it.first) },
                { if (it.first.isInterface) 1 else 0 },
                { it.first.name }
            )
        ).flatMap { it.second }
    }

    fun getScriptProperty(obj: Any, key: String): Any? {
        for (property in getScriptProperty(obj)) {
            val result = (property as ScriptProperty<Any>).read(obj, key)
            if (result !== ScriptProperty.UNSUPPORTED) {
                return result
            }
        }
        return null
    }

    class Set(val instance: ParsedAction<*>, val key: String, val value: ParsedAction<*>) : ScriptAction<Void>() {

        override fun run(frame: ScriptFrame): CompletableFuture<Void> {
            val future = CompletableFuture<Void>()
            frame.newFrame(instance).run<Any>().whenComplete { instance, err ->
                if (err != null) {
                    future.completeExceptionally(err)
                    return@whenComplete
                }
                if (instance == null) {
                    warning(
                        """
                            属性对象不能为空。
                            Property object must be not null.
                        """.t()
                    )
                    future.complete(null)
                    return@whenComplete
                }
                frame.newFrame(value).run<Any?>().whenComplete close@{ value, valueErr ->
                    if (valueErr != null) {
                        future.completeExceptionally(valueErr)
                        return@close
                    }
                    try {
                        val propertyList = getScriptProperty(instance)
                        for (property in propertyList) {
                            if ((property as ScriptProperty<Any>).write(instance, key, value)) {
                                future.complete(null)
                                return@close
                            }
                        }
                        val prop = "${instance.javaClass.simpleName}[$key]"
                        warning(
                            """
                                $prop 尚未支持。
                                $prop not supported yet.
                            """.t()
                        )
                        future.complete(null)
                    } catch (ex: Throwable) {
                        future.completeExceptionally(ex)
                    }
                }
            }
            return future
        }
    }

    class Get(val instance: ParsedAction<*>, val key: String) : ScriptAction<Any?>() {

        override fun run(frame: ScriptFrame): CompletableFuture<Any?> {
            return frame.newFrame(instance).run<Any>().thenApply { instance ->
                if (instance == null) {
                    warning(
                        """
                            属性对象不能为空。
                            Property object must be not null.
                        """.t()
                    )
                    return@thenApply null
                }
                val propertyList = getScriptProperty(instance)
                for (property in propertyList) {
                    val result = (property as ScriptProperty<Any>).read(instance, key)
                    if (result !== ScriptProperty.UNSUPPORTED) {
                        return@thenApply result
                    }
                }
                val prop = "${instance.javaClass.simpleName}[$key]"
                warning(
                    """
                        $prop 尚未支持。
                        $prop not supported yet.
                    """.t()
                )
                return@thenApply null
            }
        }
    }
}
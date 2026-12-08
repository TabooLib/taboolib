package taboolib.common.light

import java.io.File
import java.util.ArrayDeque
import java.util.Locale

/**
 * 轻插件依赖有向无环图（DAG）解析工具：负责 ID 归一化、拓扑加载排序、卸载硬依赖校验与级联重载链路计算。
 */
internal object LightPluginGraph {

    fun normalizeKey(id: String): String {
        return id.trim().lowercase(Locale.ROOT)
    }

    /** 返回直接硬依赖目标插件的已加载插件 ID；软依赖不阻止卸载。 */
    fun hardDependents(targetKey: String, loaded: Map<String, LightPlugin>): List<String> {
        val target = loaded[targetKey] ?: return emptyList()
        return loaded.values.filter { other -> other !== target && other.descriptor.depends.any { normalizeKey(it) == targetKey } }.map { it.id }
    }

    /** 沿硬、软依赖反向查找受重载影响的插件，包含根插件自身。 */
    fun dependentChain(rootKey: String, loaded: Map<String, LightPlugin>): List<LightPlugin> {
        if (rootKey !in loaded) return emptyList()
        val dependents = mutableMapOf<String, MutableList<String>>()
        for ((key, plugin) in loaded) {
            for (dep in plugin.descriptor.depends + plugin.descriptor.softDepends) {
                dependents.getOrPut(normalizeKey(dep)) { mutableListOf() }.add(key)
            }
        }
        val visited = mutableSetOf(rootKey)
        val queue = ArrayDeque(listOf(rootKey))
        while (queue.isNotEmpty()) {
            for (key in dependents[queue.removeFirst()].orEmpty()) {
                if (visited.add(key)) queue.add(key)
            }
        }
        // 遍历只确定范围；按原加载顺序返回，调用方才能逆序卸载。
        return loaded.filterKeys { it in visited }.values.toList()
    }

    /** 沿硬、软依赖反向查找直接或间接依赖指定原生插件的全部已加载轻插件，按原加载顺序返回以便逆序卸载。 */
    fun nativeDependentChain(nativePluginId: String, loaded: Map<String, LightPlugin>): List<LightPlugin> {
        val nativeKey = normalizeKey(nativePluginId)
        if (nativeKey in loaded) return emptyList()
        val dependents = mutableMapOf<String, MutableList<String>>()
        val roots = mutableListOf<String>()
        for ((key, plugin) in loaded) {
            for (dep in plugin.descriptor.depends + plugin.descriptor.softDepends) {
                val depKey = normalizeKey(dep)
                dependents.getOrPut(depKey) { mutableListOf() }.add(key)
                if (depKey == nativeKey) {
                    roots.add(key)
                }
            }
        }
        if (roots.isEmpty()) return emptyList()
        val visited = linkedSetOf<String>()
        val queue = ArrayDeque<String>()
        for (root in roots) {
            if (visited.add(root)) queue.add(root)
        }
        while (queue.isNotEmpty()) {
            for (key in dependents[queue.removeFirst()].orEmpty()) {
                if (visited.add(key)) queue.add(key)
            }
        }
        return loaded.filterKeys { it in visited }.values.toList()
    }

    /** 返回本批次可加载插件的拓扑顺序；其余插件的失败原因写入 [errors]。 */
    fun topologicalOrder(
        pending: Map<String, Pair<File, LightPluginDescriptor>>,
        alreadyLoaded: Set<String>,
        isNativePresent: (String) -> Boolean,
        errors: MutableList<LightPluginResult>,
    ): List<Pair<File, LightPluginDescriptor>> {
        val valid = linkedSetOf<String>()
        for ((key, candidate) in pending) {
            val (_, desc) = candidate
            val missing = desc.depends.filter { dep ->
                val depKey = normalizeKey(dep)
                depKey !in pending && depKey !in alreadyLoaded && !isNativePresent(dep)
            }
            if (missing.isEmpty()) {
                valid.add(key)
            } else {
                errors += LightPluginResult(false, desc.id, "LightPlugin '${desc.id}' is missing required plugin(s): ${missing.joinToString()}")
            }
        }
        val dependents = mutableMapOf<String, MutableList<String>>()
        val inDegree = linkedMapOf<String, Int>()
        for (key in valid) {
            val (_, desc) = pending.getValue(key)
            var count = 0
            for (dep in desc.depends) {
                val depKey = normalizeKey(dep)
                if (depKey in valid) {
                    dependents.getOrPut(depKey) { mutableListOf() }.add(key)
                    count++
                } else if (depKey !in alreadyLoaded && !isNativePresent(dep)) {
                    // 被筛掉的硬依赖仍阻止当前插件入队。
                    count++
                }
            }
            for (dep in desc.softDepends) {
                val depKey = normalizeKey(dep)
                if (depKey !in valid) continue
                dependents.getOrPut(depKey) { mutableListOf() }.add(key)
                count++
            }
            inDegree[key] = count
        }
        val queue = ArrayDeque(inDegree.filterValues { it == 0 }.keys)
        val ordered = mutableListOf<Pair<File, LightPluginDescriptor>>()
        while (queue.isNotEmpty()) {
            val key = queue.removeFirst()
            ordered += pending.getValue(key)
            for (next in dependents[key].orEmpty()) {
                val remaining = inDegree.getValue(next) - 1
                inDegree[next] = remaining
                if (remaining == 0) queue.add(next)
            }
        }
        // 剩余插件不一定在环上，也可能只是依赖了无法加载的插件。
        for ((key, degree) in inDegree) {
            if (degree == 0) continue
            val (_, desc) = pending.getValue(key)
            errors += LightPluginResult(false, desc.id, "LightPlugin '${desc.id}' has cyclic or unsatisfied dependencies: ${desc.depends.joinToString()}")
        }
        return ordered
    }
}

package taboolib.module.incision.runtime

/** 在发布快照前排序。旧节点同优先级保持声明顺序；依赖缺席时不创建虚拟节点。 */
internal object AdviceOrdering {
    data class Constraints(val before: Set<String>, val after: Set<String>)

    fun declare(entry: AdviceEntry, before: Set<String>, after: Set<String>) {
        if (before.isNotEmpty() || after.isNotEmpty()) {
            entry.ordering = Constraints(before.toSet(), after.toSet())
        }
    }

    fun key(entry: AdviceEntry): String = if (entry.pluginName.isBlank() || entry.id.startsWith("${entry.pluginName}:")) {
        entry.id
    } else "${entry.pluginName}:${entry.id}"

    fun sort(entries: List<AdviceEntry>): List<AdviceEntry> {
        val ranked = entries.sortedByDescending { it.priority }
        if (ranked.none { it.ordering != null }) return ranked
        val byName = ranked.indices.groupBy { key(ranked[it]) }
        val edges = Array(ranked.size) { mutableSetOf<Int>() }
        val incoming = IntArray(ranked.size)
        fun edge(from: Int, to: Int) {
            if (edges[from].add(to)) incoming[to]++
        }
        ranked.forEachIndexed { index, entry ->
            val order = entry.ordering ?: return@forEachIndexed
            order.before.forEach { name -> byName[name]?.forEach { edge(index, it) } }
            order.after.forEach { name -> byName[name]?.forEach { edge(it, index) } }
        }
        val ready = java.util.PriorityQueue<Int>()
        incoming.indices.filterTo(ready) { incoming[it] == 0 }
        val result = ArrayList<AdviceEntry>(ranked.size)
        while (ready.isNotEmpty()) {
            val next = ready.remove()
            result.add(ranked[next])
            edges[next].forEach { if (--incoming[it] == 0) ready.add(it) }
        }
        require(result.size == ranked.size) {
            "Incision cyclic ordering: " + incoming.indices.filter { incoming[it] > 0 }.joinToString { key(ranked[it]) }
        }
        return result
    }
}

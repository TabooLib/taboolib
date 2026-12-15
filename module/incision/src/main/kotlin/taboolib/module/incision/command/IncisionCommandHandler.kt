package taboolib.module.incision.command

import taboolib.module.incision.dsl.Scalpel
import taboolib.module.incision.runtime.SurgeryRegistry
import taboolib.module.incision.runtime.TheatreDispatcher
import taboolib.module.incision.runtime.CanonicalBridge
import taboolib.module.incision.runtime.AdviceOrdering
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.diagnostic.ConflictAnalyzer
import taboolib.module.incision.diagnostic.BytecodeDiff
import taboolib.module.incision.diagnostic.IncisionDiagnostics

/**
 * 不强依赖 TabooLib 命令系统的"命令处理器"。
 *
 * 调用方在自己插件里挂 TabooLib `@CommandHeader`，把子命令路由到本对象的方法。
 * 这样 incision 模块本身仍 platform-agnostic。
 *
 * 子命令：
 * - `list`   列出所有切术
 * - `show <id>`  打印某切术详情
 * - `heal <id>`  卸载该切术
 * - `dump`   打印 dispatcher 链快照
 * - `plugins` 按 pluginName 分组展示 advice
 */
object IncisionCommandHandler {

    fun traceNext(target: MethodCoordinate) = IncisionDiagnostics.start(target.signature, once = true)
    fun trace(): String = IncisionDiagnostics.trace().joinToString("\n")
    fun startProfile(target: MethodCoordinate? = null) = IncisionDiagnostics.start(target?.signature)
    fun stopProfile() = IncisionDiagnostics.stop()
    fun clearProfile() = IncisionDiagnostics.clear()
    fun profile(): String = IncisionDiagnostics.measurements().joinToString("\n") {
        "${it.target} ${it.advice ?: "[dispatch]"} calls=${it.calls} failures=${it.failures} total=${it.totalNs}ns p95=${it.p95Ns}ns p99=${it.p99Ns}ns"
    }
    fun loaders(): String = IncisionDiagnostics.loaders().joinToString("\n")
    fun exportJson(): String = IncisionDiagnostics.json()
    fun diff(before: ByteArray, after: ByteArray): String = BytecodeDiff.compare(before, after)

    /** 仅读现存快照，不为诊断请求创建新的空 chain。 */
    fun inspect(target: MethodCoordinate): String = buildString {
        val entries = TheatreDispatcher.findChain(target)?.list().orEmpty()
        appendLine("[Incision] $target entries=${entries.size}")
        appendLine(taboolib.module.incision.runtime.SharedWeavePlan.describe(target.owner))
        entries.forEachIndexed { index, entry ->
            appendLine("  $index ${AdviceOrdering.key(entry)} ${entry.kind} priority=${entry.priority} enabled=${entry.enabled} source=${entry.sourceKind}")
            entry.ordering?.let { appendLine("    before=${it.before} after=${it.after}") }
            entry.siteSpec?.let { appendLine("    site=${it.anchor} ordinal=${it.ordinal} matches=${it.minMatches}..${it.maxMatches}") }
        }
        ConflictAnalyzer.analyze(target).forEach { appendLine("  ${it.severity}: ${it.message}") }
    }

    fun leases(): String = "[Incision] dispatchers=${CanonicalBridge.localLeaseCount()} plugins=${CanonicalBridge.pluginLeaseCount() ?: "unknown"}"

    fun conflicts(): String = ConflictAnalyzer.analyzeAll().joinToString("\n") { report ->
        "${report.severity} ${report.target}: ${report.message} [${report.involved.joinToString { AdviceOrdering.key(it) }}]"
    }

    fun list(): String = buildString {
        val all = SurgeryRegistry.list()
        appendLine("[Incision] sutures (${all.size}):")
        for (s in all) {
            appendLine("  ${s.id} state=${s.state} targets=${s.targets.size}")
        }
    }

    fun show(id: String): String {
        val s = Scalpel.find(id) ?: return "[Incision] not found: $id"
        return buildString {
            appendLine("[Incision] $id")
            appendLine("  state : ${s.state}")
            appendLine("  holder: ${s.holder.qualifiedName}")
            for (t in s.targets) {
                appendLine("  target: ${t.signature}")
                val chain = TheatreDispatcher.findChain(t)?.list().orEmpty()
                for (e in chain) {
                    appendLine("    advice id=${e.id} kind=${e.kind} pri=${e.priority} enabled=${e.enabled}")
                }
            }
        }
    }

    fun heal(id: String): String {
        val s = Scalpel.find(id) ?: return "[Incision] not found: $id"
        return if (s.heal()) "[Incision] healed $id" else "[Incision] heal failed (already healed?)"
    }

    fun dump(): String = buildString {
        appendLine("[Incision] dispatcher dump:")
        for (s in SurgeryRegistry.list()) {
            for (t in s.targets) {
                val chain = TheatreDispatcher.findChain(t)?.list().orEmpty()
                if (chain.isEmpty()) continue
                appendLine("  ${t.signature} (${chain.size} advice)")
                for (e in chain) appendLine("    - ${e.id} kind=${e.kind} pri=${e.priority}")
            }
        }
    }

    fun plugins(): String = buildString {
        val byPlugin = SurgeryRegistry.list().groupBy { it.id.substringBefore('#').substringBefore('.', "?") }
        appendLine("[Incision] sutures by holder package (${byPlugin.size}):")
        for ((k, v) in byPlugin) {
            appendLine("  $k: ${v.size}")
            for (s in v) appendLine("    - ${s.id}")
        }
    }
}

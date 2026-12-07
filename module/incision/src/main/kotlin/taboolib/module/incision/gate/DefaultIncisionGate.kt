package taboolib.module.incision.gate

import taboolib.module.incision.diagnostic.Forensics
import taboolib.module.incision.diagnostic.Trauma
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 默认 IncisionGate 实现。
 *
 * 加载路径取决于 [GateBootstrapper]:
 * - 理想路径：被推进系统 ClassLoader（通过 Instrumentation.appendToSystemClassLoaderSearch）
 * - Fallback：退回 6.5 共享内核进程内单例
 *
 * 本类只用 [IncisionGateApi] 的基础类型参数，避免跨 ClassLoader 类型泄漏。
 */
class DefaultIncisionGate(private val apiVersion: Int) : IncisionGateApi {

    private val registryLock = Any()
    private val chains = ConcurrentHashMap<String, GlobalChain>()
    private val implanted = ConcurrentHashMap<String, Boolean>()
    private val seq = AtomicLong()

    override fun apiVersion(): Int = apiVersion

    override fun supportedAdviceTypes(): Set<String> =
        setOf("LEAD", "TRAIL", "SPLICE", "GRAFT", "BYPASS", "TRIM", "EXCISE")

    override fun ensureImplanted(targetSignature: String, weaver: BytecodeWeaverProxy): Boolean {
        val prev = implanted.putIfAbsent(targetSignature, true)
        if (prev != null) return false
        // 触发 weaver.transform（调用方负责实际 retransform）
        try {
            weaver.transform(weaver.ownerClass(), ByteArray(0))
        } catch (t: Throwable) {
            Forensics.warn("IncisionGate ensureImplanted 触发 weaver 失败: ${t.message}")
        }
        return true
    }

    override fun register(targetSignature: String, advice: AdviceProxy): GlobalSutureToken {
        val chain = synchronized(registryLock) {
            chains.computeIfAbsent(targetSignature) { GlobalChain(it) }.also { it.add(advice) }
        }
        val token = TokenImpl(targetSignature, advice.incisionId, advice.pluginName, seq.incrementAndGet())
        // 冲突分析
        ConflictAnalyzer.analyze(chain)
        return token
    }

    override fun unregister(token: GlobalSutureToken): Boolean {
        synchronized(registryLock) {
            val chain = chains[token.targetSignature] ?: return false
            val removed = chain.removeById(token.incisionId)
            if (chain.isEmpty()) {
                chains.remove(token.targetSignature, chain)
                implanted.remove(token.targetSignature)
            }
            return removed
        }
    }

    override fun dispatch(targetSignature: String, self: Any?, args: Array<Any?>): Any? {
        val chain = chains[targetSignature] ?: return null
        val ordered = chain.snapshot()
        if (ordered.isEmpty()) return null
        // 逐条调用 advice，遇到返回 non-null 的 Bypass/Excise 即视为终止
        var finalResult: Any? = null
        for (advice in ordered) {
            val r = try { advice.invoke(targetSignature, self, args) } catch (t: Throwable) {
                Forensics.error("[gate.dispatch] ${advice.incisionId} 抛出异常", t); null
            }
            if (r != null && (advice.kind == "BYPASS" || advice.kind == "EXCISE")) {
                return r
            }
            if (r != null && advice.kind == "SPLICE") {
                finalResult = r
            }
        }
        return finalResult
    }

    override fun listByPlugin(pluginName: String): List<String> {
        val out = mutableListOf<String>()
        for ((_, chain) in chains) {
            out += chain.snapshot().filter { it.pluginName == pluginName }.map { it.incisionId }
        }
        return out
    }

    override fun healByClassLoader(cl: ClassLoader): Int {
        synchronized(registryLock) {
            var n = 0
            for ((target, chain) in chains.entries.toList()) {
                n += chain.removeByClassLoader(cl)
                if (chain.isEmpty()) {
                    chains.remove(target, chain)
                    implanted.remove(target)
                }
            }
            return n
        }
    }

    private class GlobalChain(val targetSignature: String) {
        @Volatile
        private var entries: List<AdviceProxy> = emptyList()

        @Synchronized
        fun add(a: AdviceProxy) {
            val current = entries
            val updated = ArrayList<AdviceProxy>(current.size + 1)
            for (e in current) {
                if (e.incisionId != a.incisionId) updated.add(e)
            }
            updated.add(a)
            updated.sortByDescending { it.priority }
            entries = java.util.Collections.unmodifiableList(updated)
        }

        @Synchronized
        fun removeById(id: String): Boolean {
            val current = entries
            if (current.none { it.incisionId == id }) return false
            val updated = ArrayList<AdviceProxy>(current.size)
            for (e in current) {
                if (e.incisionId != id) updated.add(e)
            }
            entries = if (updated.isEmpty()) emptyList() else java.util.Collections.unmodifiableList(updated)
            return true
        }

        @Synchronized
        fun removeByClassLoader(cl: ClassLoader): Int {
            val current = entries
            var n = 0
            val kept = ArrayList<AdviceProxy>(current.size)
            for (e in current) {
                if (e.classLoader() === cl) {
                    n++
                } else {
                    kept.add(e)
                }
            }
            if (n > 0) {
                entries = if (kept.isEmpty()) emptyList() else java.util.Collections.unmodifiableList(kept)
            }
            return n
        }

        fun snapshot(): List<AdviceProxy> = entries
        fun isEmpty(): Boolean = entries.isEmpty()
    }

    private data class TokenImpl(
        override val targetSignature: String,
        override val incisionId: String,
        override val pluginName: String,
        val seq: Long,
    ) : GlobalSutureToken
}

/**
 * 启动期冲突分析。
 */
object ConflictAnalyzer {

    fun analyze(chain: Any) {
        // 通过反射访问 chain.snapshot()，避免耦合 DefaultIncisionGate 的内部类类型。
        val snapshotMethod = try {
            chain.javaClass.getDeclaredMethod("snapshot").apply { isAccessible = true }
        } catch (_: Throwable) { return }
        @Suppress("UNCHECKED_CAST")
        val list = snapshotMethod.invoke(chain) as? List<AdviceProxy> ?: return

        val excises = list.filter { it.kind == "EXCISE" }
        if (excises.size > 1) {
            val target = resolveTargetSignature(chain)
            Forensics.report(Trauma.Conflict.MultipleExcise(
                taboolib.module.incision.api.MethodCoordinate(target, "", ""),
                excises.map { "${it.pluginName}:${it.incisionId}" }
            ))
        }
        val bypasses = list.filter { it.kind == "BYPASS" }
        if (bypasses.size > 1) {
            val target = resolveTargetSignature(chain)
            Forensics.report(Trauma.Conflict.BypassOverlap(
                taboolib.module.incision.api.MethodCoordinate(target, "", ""),
                bypasses.map { "${it.pluginName}:${it.incisionId}" }
            ))
        }
    }

    private fun resolveTargetSignature(chain: Any): String {
        return try {
            chain.javaClass.getMethod("getTargetSignature").invoke(chain)?.toString() ?: "?"
        } catch (_: Throwable) {
            try { chain.javaClass.getField("targetSignature").get(chain)?.toString() ?: "?" } catch (_: Throwable) { "?" }
        }
    }
}

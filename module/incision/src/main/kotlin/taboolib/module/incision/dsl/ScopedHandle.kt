package taboolib.module.incision.dsl

import taboolib.module.incision.api.Suture
import taboolib.module.incision.api.Theatre
import taboolib.module.incision.runtime.SurgeryRegistry
import taboolib.module.incision.runtime.TheatreDispatcher

/**
 * `scalpel.scoped { }` 返回的作用域句柄。调用 [run] 进入作用域，块结束自动 heal。
 */
class ScopedHandle internal constructor(private val block: ScalpelBuilder.() -> Unit) {

    fun <R> run(body: () -> R): R {
        val suture = Scalpel.transient(block)
        return try {
            body()
        } finally {
            suture.heal()
        }
    }
}

/**
 * 线程局部切术 — 所有 advice 默认附带谓词"当前线程需已 activate"。
 *
 * 支持同线程嵌套重入（按深度计数）、异常安全恢复，并在退出或 heal 时彻底 remove ThreadLocal 槽位，避免脏状态残留。
 */
class ThreadLocalSuture internal constructor(
    callerClass: Class<*>?,
    block: ScalpelBuilder.() -> Unit,
) : AutoCloseable {

    internal constructor(block: ScalpelBuilder.() -> Unit) : this(null, block)

    private val activeDepth = ThreadLocal<Int>()

    @Volatile
    private var healed = false

    private val suture: Suture

    init {
        val builder = ScalpelBuilder().apply(block)
        // 给所有 pending 复合 per-thread 谓词，保留用户自定义的 where 谓词而不是覆盖
        val wrapped = builder.pending.map { p ->
            val originalPredicate = p.predicate
            p.copy(predicate = { theatre: Theatre ->
                isActiveOnCurrentThread() && (originalPredicate == null || originalPredicate(theatre))
            })
        }
        builder.pending.clear()
        builder.pending.addAll(wrapped)

        val cls = callerClass ?: resolveCallerClass()
        val resolvedName = cls?.name ?: "unknown"
        val id = "$resolvedName#tls-${TransientCounter.next()}"
        val holder = try { cls?.getDeclaredField("INSTANCE")?.apply { isAccessible = true }?.get(null) } catch (_: Throwable) { null }
            ?: error("threadLocal 调用点不是 object")
        val (targets, entries) = builder.materialize(id, holder)
        for (e in entries) TheatreDispatcher.register(e)
        Scalpel.installWeaver(entries)
        suture = SutureImpl(id, targets, holder::class, entries)
        SurgeryRegistry.register(id, suture)
    }

    /** 当前线程是否处于激活状态。 */
    fun isActiveOnCurrentThread(): Boolean = !healed && (activeDepth.get() ?: 0) > 0

    /** 当前线程嵌套激活深度（0 表示未激活）。 */
    fun activationDepthOnCurrentThread(): Int = if (healed) 0 else (activeDepth.get() ?: 0)

    fun activateOnCurrentThread() {
        if (healed) return
        activeDepth.set((activeDepth.get() ?: 0) + 1)
    }

    fun deactivateOnCurrentThread() {
        val cur = activeDepth.get() ?: return
        if (cur <= 1) {
            activeDepth.remove()
        } else {
            activeDepth.set(cur - 1)
        }
    }

    /** 在当前线程激活状态下执行 [body]，无论正常返回或抛出异常都严格恢复嵌套深度并清理 ThreadLocal。 */
    inline fun <R> runActive(body: () -> R): R {
        activateOnCurrentThread()
        return try {
            body()
        } finally {
            deactivateOnCurrentThread()
        }
    }

    fun heal(): Boolean {
        val ok = suture.heal()
        if (ok) {
            healed = true
            activeDepth.remove()
        }
        return ok
    }

    override fun close() { heal() }

    private fun resolveCallerClass(): Class<*>? {
        val callerName = Thread.currentThread().stackTrace.firstOrNull { st ->
            !st.className.startsWith("taboolib.module.incision.") &&
                !st.className.startsWith("java.") &&
                !st.className.startsWith("jdk.") &&
                !st.className.startsWith("kotlin.")
        }?.className?.substringBefore('$') ?: return null
        val activeCl = taboolib.common.TabooLib.activeContextOrNull()?.pluginClassLoader
        return (if (activeCl != null) runCatching { Class.forName(callerName, false, activeCl) }.getOrNull() else null)
            ?: runCatching { Class.forName(callerName, false, Thread.currentThread().contextClassLoader) }.getOrNull()
            ?: runCatching { Class.forName(callerName, false, ThreadLocalSuture::class.java.classLoader) }.getOrNull()
    }
}

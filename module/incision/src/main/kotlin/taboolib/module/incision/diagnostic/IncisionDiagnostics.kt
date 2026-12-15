package taboolib.module.incision.diagnostic

import taboolib.module.incision.runtime.AdviceEntry
import taboolib.module.incision.runtime.AdviceOrdering
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One scoped recording per runtime. No handler, argument, result or Throwable is retained.
 * Numeric durations are inclusive; percentiles represent the last 512 samples for each key.
 */
object IncisionDiagnostics {
    data class Measurement(
        val target: String, val advice: String?, val calls: Long, val failures: Long,
        val totalNs: Long, val p95Ns: Long, val p99Ns: Long,
    )

    private class Samples {
        private val window = LongArray(512)
        private var calls = 0L
        private var failures = 0L
        private var totalNs = 0L

        fun add(ns: Long, failed: Boolean) {
            window[(calls % window.size).toInt()] = ns
            calls++
            totalNs += ns
            if (failed) failures++
        }

        fun read(target: String, advice: String?): Measurement {
            val sorted = window.copyOf(minOf(calls, window.size.toLong()).toInt()).apply { sort() }
            fun percentile(p: Int) = sorted[(sorted.size * p + 99) / 100 - 1]
            return Measurement(target, advice, calls, failures, totalNs, percentile(95), percentile(99))
        }
    }

    private class Recording(val signature: String?, val once: Boolean) {
        val claimed = AtomicBoolean()
        val counters = linkedMapOf<Pair<String, String?>, Samples>()
        val watched = ArrayDeque<LoaderRef>()
        var dropped = 0L
        @Volatile var trace: List<String> = emptyList()
        @Volatile var active = true

        @Synchronized fun add(target: String, advice: String?, ns: Long, failed: Boolean) {
            val key = target to advice
            val samples = counters[key] ?: if (counters.size < 1024) Samples().also { counters[key] = it } else null
            if (samples == null) dropped++ else samples.add(ns, failed)
        }
    }

    private class LoaderRef(loader: ClassLoader) : WeakReference<ClassLoader>(loader) {
        val label = loader.javaClass.name + "@" + Integer.toHexString(System.identityHashCode(loader))
    }

    private class Frame(val recording: Recording, val target: String) {
        val events = if (recording.once) ArrayList<String>() else null
        fun record(event: String) {
            val trace = events ?: return
            if (trace.size < 256) trace.add(event) else if (trace.size == 256) trace.add("truncated")
        }
    }

    @Volatile private var recording: Recording? = null
    private val current = ThreadLocal<Frame>()

    val enabled: Boolean get() = recording?.active == true

    /** A null signature matches any target. Starting a recording resets previous results. */
    fun start(signature: String? = null, once: Boolean = false) {
        require(signature == null || signature.isNotBlank()) { "Specify an exact target or null" }
        recording = Recording(signature, once)
    }

    fun stop() { recording?.active = false }
    fun clear() { recording = null }

    internal fun <T> invocation(signature: String, block: () -> T): T {
        val state = recording ?: return block()
        val parent = current.get()
        if (!state.active || (state.signature != null && state.signature != signature) ||
            (state.once && !state.claimed.compareAndSet(false, true))) {
            // A nested, unselected invocation must not appear as part of the outer trace.
            if (parent == null) return block()
            current.remove()
            return try { block() } finally { current.set(parent) }
        }
        val frame = Frame(state, signature)
        current.set(frame)
        return try {
            measure(frame, null, block)
        } finally {
            if (parent == null) current.remove() else current.set(parent)
            if (state.once) {
                state.trace = frame.events.orEmpty().toList()
                state.active = false
            }
        }
    }

    internal fun <T> node(entry: AdviceEntry, block: () -> T): T {
        val frame = current.get() ?: return block()
        return measure(frame, AdviceOrdering.key(entry), block)
    }

    internal fun mark(event: String) { current.get()?.record(event) }

    private fun <T> measure(frame: Frame, advice: String?, block: () -> T): T {
        val name = advice ?: frame.target
        if (frame.events != null) frame.record("enter $name")
        val start = System.nanoTime()
        var error: String? = null
        return try {
            block()
        } catch (failure: Throwable) {
            error = failure.javaClass.name
            throw failure
        } finally {
            val elapsed = System.nanoTime() - start
            frame.recording.add(frame.target, advice, elapsed, error != null)
            if (frame.events != null) frame.record("exit $name ${elapsed}ns ${error ?: "ok"}")
        }
    }

    /** A still-live weak reference suggests investigation, not proof of a leak. Never forces GC. */
    fun watchUnload(loader: ClassLoader) {
        val state = recording ?: return
        if (!state.active) return
        synchronized(state) {
            if (state.watched.any { it.get() === loader }) return
            if (state.watched.size == 128) state.watched.removeFirst()
            state.watched.addLast(LoaderRef(loader))
        }
    }

    private fun loaders(state: Recording) = synchronized(state) {
        state.watched.map { ref -> ref.label + if (ref.get() == null) " collected" else " still-live" }
    }

    private fun measurements(state: Recording) = synchronized(state) {
        state.counters.map { (key, samples) -> samples.read(key.first, key.second) }
    }

    fun loaders(): List<String> = recording?.let { loaders(it) }.orEmpty()
    fun measurements(): List<Measurement> = recording?.let { measurements(it) }.orEmpty()
    fun trace(): List<String> = recording?.trace.orEmpty().toList()

    private fun String.quoted(): String = buildString {
        append('"')
        for (c in this@quoted) when (c) {
            '"', '\\' -> append('\\').append(c)
            else -> if (c < ' ' || c.isSurrogate()) append("\\u").append(c.code.toString(16).padStart(4, '0')) else append(c)
        }
        append('"')
    }

    fun json(): String {
        val state = recording ?: return "{\"enabled\":false,\"dropped\":0,\"measurements\":[],\"trace\":[],\"loaders\":[]}"
        return synchronized(state) {
            val rows = measurements(state).joinToString(",") {
                "{\"target\":${it.target.quoted()},\"advice\":${it.advice?.quoted()},\"calls\":${it.calls}," +
                    "\"failures\":${it.failures},\"totalNs\":${it.totalNs},\"p95Ns\":${it.p95Ns},\"p99Ns\":${it.p99Ns}}"
            }
            val trace = state.trace.joinToString(",") { it.quoted() }
            val loaders = loaders(state).joinToString(",") { it.quoted() }
            "{\"enabled\":${state.active},\"dropped\":${state.dropped},\"measurements\":[$rows],\"trace\":[$trace],\"loaders\":[$loaders]}"
        }
    }
}

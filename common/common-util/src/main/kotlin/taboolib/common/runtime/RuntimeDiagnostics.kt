package taboolib.common.runtime

import taboolib.common.event.InternalEventBus

/** 只在查询时读取平台自身的运行表。未接入的指标返回 null，避免误报为零。 */
class RuntimeDiagnostics private constructor(
    private val context: PluginContext,
    private val tasks: (() -> Int)?,
    private val listeners: (() -> Int)?,
) {

    val taskCount: Int?
        get() = tasks?.invoke()

    val listenerCount: Int?
        get() = listeners?.invoke()

    val resourceCount: Int
        get() = context.closeableCount

    val internalListenerCount: Int?
        get() = InternalEventBus.listenerCount(context)

    companion object {
        private val key = ContextKey.of<RuntimeDiagnostics>("runtime.diagnostics")

        fun bind(context: PluginContext, tasks: () -> Int, listeners: (() -> Int)?) {
            context.put(key, RuntimeDiagnostics(context, tasks, listeners))
        }

        fun of(context: PluginContext): RuntimeDiagnostics {
            return context.get(key) ?: RuntimeDiagnostics(context, null, null)
        }
    }
}

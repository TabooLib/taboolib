package taboolib.expansion

import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext

class SynchronousRepeatChain<T> @JvmOverloads constructor(
    block: Cancellable.() -> T,
    period: Long,
    now: Boolean,
    delay: Long,
    ownerCtx: PluginContext? = TabooLib.activeContextOrNull(),
) : RepeatChainable<T> by ScheduledRepeatChain(block, period, now, delay, ownerCtx, async = false)

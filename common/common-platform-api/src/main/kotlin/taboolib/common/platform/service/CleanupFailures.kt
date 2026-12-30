package taboolib.common.platform.service

/** 清理完同组所有资源后统一向插件上下文报告，避免首个失败打断后续注销。 */
class CleanupFailures {

    private var first: Throwable? = null

    fun attempt(action: () -> Unit) {
        try {
            action()
        } catch (failure: Throwable) {
            val prior = first
            if (prior == null) {
                first = failure
            } else if (prior !== failure) {
                prior.addSuppressed(failure)
            }
        }
    }

    fun throwIfFailed() {
        val failure = first
        if (failure != null) throw failure
    }
}

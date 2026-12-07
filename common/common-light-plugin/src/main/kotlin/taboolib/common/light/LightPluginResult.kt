package taboolib.common.light

/**
 * 轻插件加载、卸载或热重载操作的执行结果。
 */
data class LightPluginResult(
    /** 本次操作是否执行成功。 */
    val success: Boolean,
    /** 目标轻插件 ID（或源文件名回退值）。 */
    val id: String,
    /** 面向日志与指令反馈的摘要说明。 */
    val message: String,
    /** 加载或重载成功后的活跃轻插件句柄（卸载或失败时为 `null`）。 */
    val plugin: LightPlugin? = null,
    /** 本次操作耗时（毫秒）。 */
    val durationMs: Long = 0L,
    /** 操作失败时的底层异常（成功时为 `null`）。 */
    val cause: Throwable? = null,
)

package taboolib.common.dev

import java.io.File

/**
 * 平台原生插件热重载的执行结果快照。
 */
data class DevReloadOutcome(
    /** 本次热重载是否执行成功。 */
    val success: Boolean,
    /** 目标插件名称（解析后的正式名或入参回退值）。 */
    val pluginName: String,
    /** 面向运维人员的摘要结果说明。 */
    val message: String,
    /** 参与重载的磁盘源 JAR 文件（解析失败时为 `null`）。 */
    val jarFile: File? = null,
    /** 卸载旧插件耗时（毫秒）。 */
    val unloadMs: Long = 0L,
    /** 加载新插件耗时（毫秒）。 */
    val loadMs: Long = 0L,
    /** 启用新插件耗时（毫秒）。 */
    val enableMs: Long = 0L,
    /** 全流程总耗时（毫秒）。 */
    val totalMs: Long = 0L,
    /** 执行过程中产生的非致命告警列表（按产生顺序排列）。 */
    val warnings: List<String> = emptyList(),
)

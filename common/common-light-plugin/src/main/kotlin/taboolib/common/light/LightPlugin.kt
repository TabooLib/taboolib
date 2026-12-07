package taboolib.common.light

import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.platform.PlatformSession
import java.io.File

/**
 * 已挂载的轻插件运行时句柄，封装轻插件元数据、文件位置、独立类加载器及平台生命周期会话。
 */
class LightPlugin internal constructor(
    /** 解析得到的轻插件描述符。 */
    val descriptor: LightPluginDescriptor,
    /** 轻插件源 JAR 文件路径。 */
    val sourceJar: File,
    /** 运行期实际加载的暂存副本 JAR（避免 Windows 锁住源 JAR）。 */
    val stagedJar: File,
    /** 轻插件私有数据目录。 */
    val dataFolder: File,
    /** 轻插件独立类加载器（支持显式依赖 DAG 可见与隔离卸载）。 */
    val classLoader: LightPluginClassLoader,
    /** 绑定在共享核上的平台生命周期会话。 */
    val session: PlatformSession,
    /** 加载完成时间戳（毫秒）。 */
    val loadedAt: Long = System.currentTimeMillis(),
) {

    /** 轻插件唯一逻辑 ID。 */
    val id: String
        get() = descriptor.id

    /** 轻插件版本号。 */
    val version: String
        get() = descriptor.version

    /** 轻插件绑定的微内核上下文。 */
    val context: PluginContext
        get() = session.context

    /** 轻插件当前是否处于活跃运行状态（未关闭且未中止）。 */
    val isActive: Boolean
        get() = !context.isClosed && !context.isStopped

    override fun toString(): String {
        return "LightPlugin(id=$id, version=$version, active=$isActive)"
    }
}

package taboolib.common.platform

import taboolib.common.platform.service.PlatformAdapter
import taboolib.common.platform.service.PlatformCommand
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.service.PlatformIO
import taboolib.common.platform.service.PlatformListener

/**
 * 单个插件上下文绑定的平台核心服务集合。
 */
data class PlatformServices(
    @Volatile var io: PlatformIO? = null,
    @Volatile var executor: PlatformExecutor? = null,
    @Volatile var listener: PlatformListener? = null,
    @Volatile var command: PlatformCommand? = null,
    @Volatile var adapter: PlatformAdapter? = null,
)

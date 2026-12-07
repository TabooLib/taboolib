package taboolib.platform

import taboolib.common.platform.BasicPlatformSession
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformServices
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.platform.PlatformProvider
import taboolib.common.runtime.platform.PlatformSession

/**
 * TabooLib 独立 Application 平台共享运行时装配器（通过 {@code PlatformProvider} SPI 暴露给极薄入口桥）。
 */
class AppRuntime : PlatformProvider {

    override fun platformId(): String {
        return "application"
    }

    override fun open(context: PluginContext): PlatformSession {
        context.putIfAbsent(PlatformProvider.CONTEXT_KEY, this)
        PlatformFactory.bindPlatform(
            context,
            PlatformServices(
                io = AppIO(context),
                executor = AppExecutor(context),
                command = AppCommand(context),
            ),
        )
        return BasicPlatformSession(context)
    }
}

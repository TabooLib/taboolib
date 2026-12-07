package taboolib.common.dev

import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.command.command
import taboolib.common.platform.service.PlatformCommand
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.kernel.KernelHostHandler
import taboolib.common.runtime.platform.PlatformProvider
import java.util.ServiceLoader

/**
 * 经 `ServiceLoader` 自动注册到 [KernelHooks] 的跨平台 `/taboo` 命令生命周期钩子。
 *
 * 直接通过当前承载宿主的 [PlatformCommand] 注册与注销 `/taboo` 命令，并在宿主交接时先注销旧宿主再挂载至新宿主，
 * 实现 Bukkit / Bungee / Velocity / AfyBroker / Application 零平台命令样板且卸载零 `ClassLoader` 泄漏。
 */
class DevCommandKernelHook : KernelHostHandler {

    override fun id(): String {
        return HANDLER_ID
    }

    override fun onKernelStart(hostContext: PluginContext) {
        registerOn(hostContext)
    }

    override fun onHostHandoff(oldHost: PluginContext, newHost: PluginContext) {
        unregisterFrom(oldHost)
        registerOn(newHost)
    }

    override fun onKernelStop(lastHost: PluginContext) {
        unregisterFrom(lastHost)
    }

    companion object {

        /** 向 [KernelHooks] 注册的钩子唯一标识。 */
        private const val HANDLER_ID = "taboolib:dev-command"

        /**
         * 通过指定宿主的 [PlatformCommand] 注册 `/taboo` 命令。
         */
        internal fun registerOn(hostContext: PluginContext) {
            if (PlatformFactory.getServiceOrNull<PlatformCommand>(hostContext) == null) {
                return
            }
            val platformId = PlatformProvider.resolveFor(hostContext)?.platformId().orEmpty()
            val reloaderLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { resolveReloader(platformId) }
            val platformName = formatPlatformName(platformId)
            runCatching {
                command(
                    name = DevCommandDispatcher.ROOT_COMMAND,
                    description = "TabooLib shared runtime developer commands",
                    permission = DevCommandDispatcher.PERMISSION,
                    permissionMessage = "§c[TabooLib] Permission denied (${DevCommandDispatcher.PERMISSION}).",
                    permissionDefault = PermissionDefault.OP,
                    ctx = hostContext,
                    commandBuilder = DevCommandDispatcher.commandBuilderLazy({ reloaderLazy.value }, platformName),
                )
            }
        }

        /**
         * 从指定宿主的 [PlatformCommand] 注销 `/taboo` 命令。
         */
        internal fun unregisterFrom(hostContext: PluginContext) {
            val commandService = PlatformFactory.getServiceOrNull<PlatformCommand>(hostContext) ?: return
            runCatching {
                commandService.unregisterCommand(DevCommandDispatcher.ROOT_COMMAND)
            }
        }

        private fun resolveReloader(platformId: String): DevPluginReloader? {
            if (platformId.isEmpty()) {
                return null
            }
            val loader = DevPluginReloader::class.java.classLoader
            val iterator = ServiceLoader.load(DevPluginReloader::class.java, loader).iterator()
            while (iterator.hasNext()) {
                val candidate = runCatching { iterator.next() }.getOrNull() ?: continue
                if (candidate.platformId().equals(platformId, ignoreCase = true)) {
                    return candidate
                }
            }
            return null
        }

        private fun formatPlatformName(platformId: String): String {
            return when (platformId.lowercase()) {
                "bukkit" -> "Bukkit"
                "bungee" -> "BungeeCord"
                "velocity" -> "Velocity"
                "afybroker" -> "AfyBroker"
                "application" -> "Application"
                "" -> "this platform"
                else -> platformId.replaceFirstChar { it.uppercaseChar() }
            }
        }
    }
}

package taboolib.common.light

import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.kernel.KernelHostHandler

/**
 * 经 `ServiceLoader` 自动注册到 [KernelHooks] 的原生轻插件宿主生命周期钩子。
 */
class LightPluginKernelHook : KernelHostHandler {

    override fun id(): String {
        return LightPluginRuntime.HANDLER_ID
    }

    override fun onKernelStart(hostContext: PluginContext) {
        LightPluginRuntime.startNative(hostContext)
    }

    override fun onHostHandoff(oldHost: PluginContext, newHost: PluginContext) {
        LightPluginRuntime.handoffNative(newHost)
    }

    override fun onKernelStop(lastHost: PluginContext) {
        LightPluginRuntime.stopNative()
    }

    override fun onPluginDisabling(plugin: PluginContext) {
        LightPluginRuntime.onNativePluginDetach(plugin)
    }

    override fun onPluginDetach(plugin: PluginContext) {
        LightPluginRuntime.onNativePluginDetach(plugin)
    }
}

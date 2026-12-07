package taboolib.module.nms

import taboolib.common.runtime.PluginContext
import taboolib.platform.ContextInitializer

/**
 * `bukkit-nms` 共享上下文预初始化器：
 * 在 CONST 扫描前完成 `.bin` 代理类转译，并按插件上下文绑定隔离的 [MeteorReflection] 类查找器。
 */
class NMSContextInitializer : ContextInitializer {

    override fun initialize(context: PluginContext, pluginPackage: String?) {
        NMSProxyLoader.initForContext(context, pluginPackage)
        MeteorReflection.initForContext(context)
    }
}

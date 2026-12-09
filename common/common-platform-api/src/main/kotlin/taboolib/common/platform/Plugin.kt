package taboolib.common.platform

import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.io.File

/**
 * TabooLib
 * taboolib.common.platform.Plugin
 *
 * 6.5.0 起将单插件 [Plugin] 实例收口至 [PluginContext] 的 [ContextKey] 槽位，
 * 避免共享运行时下多插件覆盖同一静态字段并在卸载时由 [PluginContext.close] 自动断开强引用。
 *
 * @author sky
 * @since 2021/6/15 6:19 下午
 */
abstract class Plugin {

    /** 当加载插件时调用。 */
    open fun onLoad() {}

    /** 当启用插件时调用。 */
    open fun onEnable() {}

    /** 当服务器启动完成时调用。 */
    open fun onActive() {}

    /** 插件热重载成功后，在新实例激活完成时调用一次。 */
    open fun onReload() {}

    /** 当卸载插件时调用。 */
    open fun onDisable() {}

    /** 重定向插件文件（用于改变 TabooLib 逻辑）。 */
    open fun nativeJarFile(): File? {
        return null
    }

    /** 重定向插件目录（用于改变 TabooLib 逻辑）。 */
    open fun nativeDataFolder(): File? {
        return null
    }

    companion object {

        private val INSTANCE_KEY = ContextKey.of<Plugin>("Plugin.instance")

        /** 获取当前插件上下文中的插件实例。 */
        @JvmStatic
        fun getInstance(): Plugin? {
            return getInstance(TabooLib.activeContext())
        }

        /** 获取指定插件上下文中的插件实例。 */
        @JvmStatic
        fun getInstance(ctx: PluginContext): Plugin? {
            return ctx.get(INSTANCE_KEY)
        }

        /** 设置当前插件上下文中的插件实例。 */
        @JvmStatic
        fun setInstance(instance: Plugin) {
            setInstance(instance, TabooLib.activeContext())
        }

        /** 设置指定插件上下文中的插件实例。 */
        @JvmStatic
        fun setInstance(instance: Plugin, ctx: PluginContext) {
            val prev = ctx.putIfAbsent(INSTANCE_KEY, instance)
            if (prev != null) {
                throw IllegalStateException("Plugin instance already set for plugin: ${ctx.pluginId}")
            }
        }
    }
}

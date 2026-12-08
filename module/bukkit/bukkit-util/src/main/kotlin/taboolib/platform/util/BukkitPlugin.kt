package taboolib.platform.util

import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import taboolib.platform.BukkitPlatform

/**
 * 当前插件的原生 Bukkit {@link JavaPlugin} 实例（L0 公共类型，单轨共享核零静态副作用）。
 */
inline val bukkitPlugin: JavaPlugin
    get() = getBukkitPlugin(TabooLib.callerContext())

fun getBukkitPlugin(ctx: PluginContext): JavaPlugin {
    return BukkitPlatform.getJavaPlugin(ctx)
}

inline val nativeBukkitPlugin: Plugin
    get() = getNativeBukkitPlugin(TabooLib.callerContext())

fun getNativeBukkitPlugin(ctx: PluginContext): Plugin {
    return BukkitPlatform.getNativePlugin(ctx)
}

package taboolib.platform;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import taboolib.common.TabooLib;
import taboolib.common.runtime.PluginContext;

/**
 * Bukkit 平台 L2 上下文访问入口（无静态单例、无 {@code <clinit>} 副作用）。
 */
public final class BukkitPlatform {

    private BukkitPlatform() {
    }

    @NotNull
    public static Plugin getNativePlugin() {
        return getNativePlugin(TabooLib.activeContext());
    }

    @NotNull
    public static Plugin getNativePlugin(@NotNull PluginContext ctx) {
        Object nativeObj = ctx.getNativePlugin();
        if (nativeObj instanceof Plugin) {
            return (Plugin) nativeObj;
        }
        throw new IllegalStateException("No Bukkit Plugin bound to PluginContext: " + ctx.getPluginId());
    }

    @NotNull
    public static JavaPlugin getJavaPlugin() {
        return getJavaPlugin(TabooLib.activeContext());
    }

    @NotNull
    public static JavaPlugin getJavaPlugin(@NotNull PluginContext ctx) {
        Object nativeObj = ctx.getNativePlugin();
        if (nativeObj instanceof JavaPlugin) {
            return (JavaPlugin) nativeObj;
        }
        throw new IllegalStateException("No JavaPlugin bound to PluginContext: " + ctx.getPluginId());
    }

    @Nullable
    public static taboolib.common.platform.Plugin getPluginInstance() {
        return getPluginInstance(TabooLib.activeContext());
    }

    @Nullable
    public static taboolib.common.platform.Plugin getPluginInstance(@NotNull PluginContext ctx) {
        return taboolib.common.platform.Plugin.getInstance(ctx);
    }
}

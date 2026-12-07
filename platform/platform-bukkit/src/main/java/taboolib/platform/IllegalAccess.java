package taboolib.platform;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.tabooproject.reflex.UnsafeAccess;
import taboolib.common.TabooLib;
import taboolib.common.runtime.PluginContext;

import java.lang.reflect.Field;
import java.util.Set;

public class IllegalAccess {

    /**
     * 移除 Spigot 的访问警告：
     * Loaded class {0} from {1} which is not a depend, softdepend or loadbefore of this plugin
     * <p>
     * 由于 Kotlin 或跨插件 API 可能被无声明依赖的 TabooLib 插件访问，这个警告十分二逼。
     */
    public static void inject() {
        PluginContext ctx = TabooLib.activeContextOrNull();
        if (ctx != null) {
            inject(ctx);
        }
    }

    public static void inject(PluginContext ctx) {
        if (ctx == null) {
            return;
        }
        ClassLoader classLoader = ctx.getPluginClassLoader();
        if (classLoader == null) {
            return;
        }
        TabooLib.debug("已屏蔽 IllegalAccess 警告，用时 {0} 毫秒。", TabooLib.execution(() -> {
            try {
                // 获取插件描述文件
                Field descriptionField = findField(classLoader.getClass(), "description");
                Field seenIllegalAccessField = findField(classLoader.getClass(), "seenIllegalAccess");
                if (descriptionField == null || seenIllegalAccessField == null) {
                    return;
                }
                PluginDescriptionFile description = UnsafeAccess.INSTANCE.get(classLoader, descriptionField);
                Set<String> accessSelf = UnsafeAccess.INSTANCE.get(classLoader, seenIllegalAccessField);
                if (description == null || accessSelf == null) {
                    return;
                }
                // 获取其他 TabooLib 插件（同时兼容 6.x *.platform.BukkitPlugin 与 7.0 *.boot.BukkitPlugin）
                for (Plugin plugin : Bukkit.getPluginManager().getPlugins()) {
                    if (plugin == null || !plugin.getClass().getName().endsWith(".BukkitPlugin")) {
                        continue;
                    }
                    ClassLoader otherCl = plugin.getClass().getClassLoader();
                    if (otherCl == null || otherCl == classLoader) {
                        continue;
                    }
                    // 伪造双方的警告记录
                    Field otherSeenField = otherCl.getClass() == classLoader.getClass() ? seenIllegalAccessField : findField(otherCl.getClass(), "seenIllegalAccess");
                    if (otherSeenField != null) {
                        Set<String> accessOther = UnsafeAccess.INSTANCE.get(otherCl, otherSeenField);
                        if (accessOther != null) {
                            accessOther.add(description.getName());
                        }
                    }
                    accessSelf.add(plugin.getName());
                }
            } catch (Throwable ignored) {
            }
        }));
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }
}

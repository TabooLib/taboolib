package taboolib.module.nms;

import taboolib.common.TabooLib;
import taboolib.common.runtime.PluginContext;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * TabooLib
 * taboolib.module.nms.PaperReflect
 *
 * @author 坏黑
 * @since 2024/7/20 16:07
 */
@SuppressWarnings("ALL")
public class MeteorReflection {

    private static final String PAPER_REFLECTION_HOLDER = "io.papermc.paper.pluginremap.reflect.PaperReflectionHolder";
    private static final String PAPER_REFLECTION_REMAPPER = "io.papermc.paper.pluginremap.reflect.ReflectionRemapper";

    private static Class<?> paperReflectionHolder;
    private static Method forName;

    private static String minecraftVersion = "UNKNOWN";

    private static boolean isMojangMapping = false;

    static {
        try {
            Class.forName("net.minecraft.core.MappedRegistry");
            isMojangMapping = true;
        } catch (Throwable ignored) {
        }
        try {
            paperReflectionHolder = (Class<Class<?>>) Class.forName(PAPER_REFLECTION_HOLDER);
            forName = paperReflectionHolder.getDeclaredMethod("forName", String.class, boolean.class, ClassLoader.class);
            forName.setAccessible(true);
        } catch (Throwable ignored) {
        }
        // 简单判断
        final Object server = getBukkitServerOrNull();
        if (server != null) {
            final String obcPackage = server.getClass().getName();
            if (obcPackage.startsWith("org.bukkit.craftbukkit.v1_")) {
                minecraftVersion = obcPackage.split("\\.")[3];
            }
        }
    }

    private static Object getBukkitServerOrNull() {
        try {
            Class<?> bukkit = Class.forName("org.bukkit.Bukkit", false, MeteorReflection.class.getClassLoader());
            return bukkit.getMethod("getServer").invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isMojangMapping() {
        return isMojangMapping;
    }

    /**
     * 共享运行时模式按插件上下文注册隔离的 Paper/Spigot ClassFinder（通过 {@code ContextKey} 存入 {@code PluginContext}，卸载随上下文清理，绝不污染共享核）。
     */
    public static void initForContext(PluginContext ctx) {
        if (ctx == null || ctx.isClosed()) {
            return;
        }
        final ClassLoader defaultLoader = ctx.getPluginClassLoader() != null
                ? ctx.getPluginClassLoader()
                : TabooLib.class.getClassLoader();
        TabooLib.setClassFinder(new TabooLib.ClassFinder() {

            @Override
            public Class<?> getClass(String name) throws ClassNotFoundException {
                return forName(name, true, defaultLoader);
            }

            @Override
            public Class<?> getClass(String name, boolean initialize) throws ClassNotFoundException {
                return forName(name, initialize, defaultLoader);
            }

            @Override
            public Class<?> getClass(String name, boolean initialize, ClassLoader classLoader) throws ClassNotFoundException {
                return forName(name, initialize, classLoader != null ? classLoader : defaultLoader);
            }
        }, ctx);
    }

    /**
     * 在 Paper 1.20.6+ 采用了 Mojang Mapping，但同时也提供了动态 remap 以向下兼容。
     * 由于 TabooLib 采用外部加载，无法直接被 Paper 接管，因此需要手动调用相关函数。
     */
    public static Class<?> forName(String name, boolean initialize, ClassLoader loader) throws ClassNotFoundException {
        if (forName != null) {
            try {
                return (Class<?>) forName.invoke(null, name, initialize, loader);
            } catch (IllegalAccessException e) {
                throw new RuntimeException(e);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof ClassNotFoundException) {
                    throw (ClassNotFoundException) cause;
                }
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                throw new RuntimeException(cause);
            }
        } else {
            /**
             * 不是 mojang mapping 的版本有：
             * - 1.21.11 及以下的全部 spigot
             * - 1.20.5 以下的 paper
             * 这些版本无法从 mojang mapping 查找 spigot deobf
             * 其余版本：
             * - 这些版本均无需从 mojang mapping 查找 spigot deobf
             * - 26.1 及以上不能查找 spigot deobf
             * - 1.20.6 及以上，paper reflection holder 提供了从 spigot deobf 查找 mojang deobf，无需提供
             *
             * 综上所述，只需要为非 mojang mapping 版本提供从 mojang mapping 查找 spigot deobf 的功能即可.
             */
            if (!isMojangMapping) {
                // 为不带版本的 obc 包名添加版本号
                if (!"UNKNOWN".equals(minecraftVersion) && name.startsWith("org.bukkit.craftbukkit.") && !name.startsWith("org.bukkit.craftbukkit.v1_")) {
                    name = "org.bukkit.craftbukkit." + minecraftVersion + "." + name.substring("org.bukkit.craftbukkit.".length());
                }
                // 处理 nms 类（同时兼容点分与斜杠键格式）
                if (name.startsWith("net.minecraft.")) {
                    java.util.Map<String, String> classMap = MinecraftVersion.INSTANCE.getPaperMapping().getClassMapMojangToSpigot();
                    String mapped = classMap.get(name);
                    if (mapped == null) {
                        String slashName = name.replace('.', '/');
                        String slashMapped = classMap.get(slashName);
                        if (slashMapped != null) {
                            mapped = slashMapped.replace('/', '.');
                        }
                    }
                    if (mapped != null) {
                        name = mapped;
                    }
                }
            }
            return Class.forName(name, initialize, loader);
        }
    }
}

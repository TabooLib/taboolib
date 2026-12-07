package taboolib.platform;

import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.java.JavaPluginLoader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import taboolib.boot.Launcher;
import taboolib.common.LifeCycle;
import taboolib.common.runtime.PluginContext;
import taboolib.common.runtime.platform.PlatformProvider;
import taboolib.common.runtime.platform.PlatformSession;

import java.io.File;
import java.util.Map;

/**
 * TabooLib 6.5/7.0 单轨微内核 Bukkit 入口（零 {@code static {}} 副作用、零共享核符号链接、零 {@code Method.invoke}）。
 * <p>
 * 打包期由 Gradle 置入插件自有包 {@code <pluginPkg>.boot.BukkitPlugin}（插件 JAR 内 0 个 {@code taboolib/} 类）。
 * 构造时由 {@link Launcher} 完成共享核挂接后，直接创建延迟链接内部类 {@link Bridge} 强类型调用共享核 {@link PlatformProvider}。
 */
public class BukkitPlugin extends JavaPlugin {

    // Each packaged plugin owns its relocated entry class, including this field.
    private static BukkitPlugin instance;
    private final Bridge bridge;

    @NotNull
    public static BukkitPlugin getInstance() {
        return instance;
    }

    public BukkitPlugin() {
        super();
        this.bridge = launch();
    }

    protected BukkitPlugin(@NotNull JavaPluginLoader loader, @NotNull PluginDescriptionFile description, @NotNull File dataFolder, @NotNull File file) {
        super(loader, description, dataFolder, file);
        this.bridge = launch();
    }

    private Bridge launch() {
        instance = this;
        PluginDescriptionFile desc = getDescription();
        String id = desc.getName();
        String ver = desc.getVersion();
        Launcher.Handle handle = Launcher.launch(getClass(), super.getFile(), JavaPlugin.class.getClassLoader(), id, createLoaderConfig());
        try {
            return new Bridge(this, handle, ver, getDataFolder());
        } catch (Throwable ex) {
            handle.close();
            throw ex;
        }
    }

    /**
     * 测试子类可覆写以注入隔离仓库/缓存配置；生产默认读取 {@code env.properties} / 系统属性。
     */
    @Nullable
    protected Map<String, String> createLoaderConfig() {
        return null;
    }

    @Override
    public void onLoad() {
        bridge.onLoad();
    }

    @Override
    public void onEnable() {
        bridge.onEnable();
    }

    @Override
    public void onDisable() {
        bridge.onDisable();
    }

    @Nullable
    @Override
    public ChunkGenerator getDefaultWorldGenerator(@NotNull String worldName, @Nullable String id) {
        return (ChunkGenerator) bridge.invokeHook("worldGenerator", worldName, id);
    }

    @Nullable
    @Override
    public BiomeProvider getDefaultBiomeProvider(@NotNull String worldName, @Nullable String id) {
        return (BiomeProvider) bridge.invokeHook("biomeProvider", worldName, id);
    }

    @NotNull
    @Override
    public File getFile() {
        return super.getFile();
    }

    /**
     * 延迟链接私有桥：仅在 {@link Launcher#launch} 挂好路由器后加载，强类型调用共享核 {@link PlatformProvider}，0 处反射。
     */
    static final class Bridge {

        private final AutoCloseable handle;
        private final PlatformSession session;

        Bridge(BukkitPlugin plugin, Launcher.Handle handle, String pluginVersion, File dataFolder) {
            this.handle = handle;
            this.session = PlatformProvider.start("bukkit", new PluginContext(plugin, handle.pluginId, plugin.getClass().getClassLoader()).pluginVersion(pluginVersion).dataFolder(dataFolder).jarFile(handle.jarFile).pluginPackage(handle.pluginPackage));
        }

        /** 仅供同包单测绕过 JavaPlugin 构造器直接验证 {@link BukkitPlugin#onDisable()} 链路。 */
        Bridge(PlatformSession session, AutoCloseable handle) {
            this.session = session;
            this.handle = handle;
        }

        void onLoad() {
            session.lifeCycle(LifeCycle.LOAD);
        }

        void onEnable() {
            session.lifeCycle(LifeCycle.ENABLE);
            session.scheduleActive();
        }

        void onDisable() {
            try {
                session.lifeCycle(LifeCycle.DISABLE);
            } finally {
                if (handle != null) {
                    try {
                        handle.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        Object invokeHook(String hookName, Object... args) {
            return session.invokeHook(hookName, args);
        }
    }
}

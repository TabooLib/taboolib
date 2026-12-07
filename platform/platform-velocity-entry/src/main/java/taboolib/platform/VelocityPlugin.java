package taboolib.platform;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import taboolib.boot.Launcher;
import taboolib.common.LifeCycle;
import taboolib.common.runtime.PluginContext;
import taboolib.common.runtime.platform.PlatformProvider;
import taboolib.common.runtime.platform.PlatformSession;

import java.io.File;
import java.nio.file.Path;

/**
 * TabooLib Velocity 平台极薄入口（零 {@code static {}} 副作用、零共享核符号链接）。
 */
@Plugin(
        id = "@plugin_id@",
        name = "@plugin_name@",
        version = "@plugin_version@"
)
public class VelocityPlugin {

    private static VelocityPlugin instance;
    private final ProxyServer server;
    private final Logger logger;
    private final Path configDirectory;
    private final Bridge bridge;

    @Inject
    public VelocityPlugin(final ProxyServer server, final Logger logger, @DataDirectory final Path configDirectory) {
        this.logger = logger;
        this.server = server;
        this.configDirectory = configDirectory;
        Plugin meta = getClass().getAnnotation(Plugin.class);
        String id = meta != null ? meta.id() : null;
        String ver = meta != null ? meta.version() : null;
        Launcher.Handle handle = Launcher.launch(getClass(), null, ProxyServer.class.getClassLoader(), id);
        try {
            File dataDir = configDirectory != null ? configDirectory.toFile() : null;
            this.bridge = new Bridge(this, handle, ver != null ? ver : "0.0.0", dataDir);
            instance = this;
        } catch (Throwable ex) {
            handle.close();
            throw ex;
        }
    }

    @Subscribe
    public void e(ProxyInitializeEvent e) {
        bridge.onLoad();
        bridge.onEnable();
    }

    @Subscribe
    public void e(ProxyShutdownEvent e) {
        bridge.onDisable();
    }

    @NotNull
    public static VelocityPlugin getInstance() {
        return instance;
    }

    public ProxyServer getServer() {
        return server;
    }

    public Logger getLogger() {
        return logger;
    }

    public Path getConfigDirectory() {
        return configDirectory;
    }

    static final class Bridge {

        private final Launcher.Handle handle;
        private final PlatformSession session;

        Bridge(VelocityPlugin plugin, Launcher.Handle handle, String pluginVersion, File dataFolder) {
            this.handle = handle;
            this.session = PlatformProvider.start("velocity", new PluginContext(plugin, handle.pluginId, plugin.getClass().getClassLoader())
                    .pluginVersion(pluginVersion)
                    .dataFolder(dataFolder)
                    .jarFile(handle.jarFile)
                    .pluginPackage(handle.pluginPackage));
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
                handle.close();
            }
        }
    }
}

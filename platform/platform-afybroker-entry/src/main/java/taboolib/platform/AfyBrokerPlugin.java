package taboolib.platform;

import net.afyer.afybroker.server.plugin.Plugin;
import net.afyer.afybroker.server.plugin.PluginDescription;
import org.jetbrains.annotations.NotNull;
import taboolib.boot.Launcher;
import taboolib.common.LifeCycle;
import taboolib.common.runtime.PluginContext;
import taboolib.common.runtime.platform.PlatformProvider;
import taboolib.common.runtime.platform.PlatformSession;

import java.io.File;

/**
 * TabooLib AfyBroker 平台极薄入口（零 {@code static {}} 副作用、零共享核符号链接）。
 */
public class AfyBrokerPlugin extends Plugin {

    private static AfyBrokerPlugin instance;
    private final Bridge bridge;

    public AfyBrokerPlugin() {
        PluginDescription desc = getDescription();
        String id = desc != null ? desc.getName() : null;
        String ver = desc != null ? desc.getVersion() : null;
        File dataFolder = (getServer() != null && desc != null) ? getDataFolder() : null;
        Launcher.Handle handle = Launcher.launch(getClass(), super.getFile(), Plugin.class.getClassLoader(), id);
        try {
            this.bridge = new Bridge(this, handle, ver != null ? ver : "0.0.0", dataFolder);
            instance = this;
        } catch (Throwable ex) {
            handle.close();
            throw ex;
        }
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

    @NotNull
    @Override
    public File getFile() {
        return super.getFile();
    }

    @NotNull
    public static AfyBrokerPlugin getInstance() {
        return instance;
    }

    static final class Bridge {

        private final Launcher.Handle handle;
        private final PlatformSession session;

        Bridge(AfyBrokerPlugin plugin, Launcher.Handle handle, String pluginVersion, File dataFolder) {
            this.handle = handle;
            this.session = PlatformProvider.start("afybroker", new PluginContext(plugin, handle.pluginId, plugin.getClass().getClassLoader())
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

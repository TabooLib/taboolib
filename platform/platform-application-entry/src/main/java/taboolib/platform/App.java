package taboolib.platform;

import taboolib.boot.Launcher;
import taboolib.common.LifeCycle;
import taboolib.common.runtime.PluginContext;
import taboolib.common.runtime.platform.PlatformProvider;
import taboolib.common.runtime.platform.PlatformSession;

import java.io.File;

/**
 * TabooLib 独立 Application 平台极薄入口（全量共享运行时、零共享核符号链接）。
 */
public class App implements AutoCloseable {

    @Override
    public void close() {
        shutdown();
    }

    private static volatile Bridge bridge;

    public static AppEnv env() {
        return new AppEnv();
    }

    public static void init() {
        setupEnv();
        App host = new App();
        Launcher.Handle handle = Launcher.launch(
                App.class, null, App.class.getClassLoader().getParent(), "application"
        );
        Bridge created;
        try {
            created = new Bridge(host, handle, "1.0.0", new File("."));
        } catch (Throwable ex) {
            handle.close();
            throw ex;
        }
        bridge = created;
        created.onLoad();
        created.onEnable();
    }

    public static void shutdown() {
        Bridge cur = bridge;
        bridge = null;
        if (cur != null) {
            cur.onDisable();
        }
    }

    static void setupEnv() {
        String command = System.getProperty("sun.java.command", "").replace(File.separator, ".");
        try {
            Class.forName(command);
            System.setProperty("taboolib.main", command);
            String group = matchGroup(command);
            System.setProperty("taboolib.group", group);
            System.out.println("Running in IDE mode. (main: " + command + ", group: " + group + ")");
        } catch (Throwable ignored) {
        }
    }

    static String matchGroup(String main) {
        String[] args = main.split("\\.");
        switch (args.length) {
            case 1:
                System.err.println("Unable to match group from main class. (main: " + main + ")");
                System.err.println("Please use App.env().group(\"xxx\") to set the group.");
                return args[0];
            case 2:
                return args[0];
            default:
                return args[0] + "." + args[1];
        }
    }

    static final class Bridge {

        private final Launcher.Handle handle;
        private final PlatformSession session;

        Bridge(App host, Launcher.Handle handle, String pluginVersion, File dataFolder) {
            this.handle = handle;
            this.session = PlatformProvider.start("application", new PluginContext(host, handle.pluginId, host.getClass().getClassLoader())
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

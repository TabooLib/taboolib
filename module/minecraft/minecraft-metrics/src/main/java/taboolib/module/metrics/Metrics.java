package taboolib.module.metrics;

import kotlin.Unit;
import taboolib.common.TabooLib;
import taboolib.common.io.FileCreateKt;
import taboolib.common.platform.Platform;
import taboolib.common.platform.function.AdapterKt;
import taboolib.common.platform.function.ExecutorKt;
import taboolib.common.platform.function.IOKt;
import taboolib.common.runtime.PluginContext;
import taboolib.common.runtime.ScopedContext;
import taboolib.module.configuration.SecuredFile;

import java.io.File;
import java.util.Map;
import java.util.UUID;

@SuppressWarnings("deprecation")
public class Metrics {

    private MetricsBase metricsBase;

    /**
     * Creates a new Metrics instance.
     *
     * @param serviceId The id of the service. It can be found at <a
     *                  href="https://bstats.org/what-is-my-plugin-id">What is my plugin id?</a>
     */
    public Metrics(int serviceId, String pluginVersion, Platform runningPlatform) {
        if (Platform.CURRENT != runningPlatform) {
            return;
        }
        final PluginContext ownerCtx = TabooLib.activeContextOrNull();
        // Get the config file
        File dataFolder = ownerCtx != null ? IOKt.getDataFolder(ownerCtx) : IOKt.getDataFolder();
        File bStatsFolder = new File(dataFolder.getParentFile(), "bStats");
        File configFile = FileCreateKt.newFile(bStatsFolder, "config.yml", true, false);
        SecuredFile config = SecuredFile.Companion.loadConfiguration(configFile);
        if (!config.contains("serverUUID")) {
            config.set("enabled", true);
            config.set("serverUUID", UUID.randomUUID().toString());
            config.set("logFailedRequests", false);
            config.set("logSentData", false);
            config.set("logResponseStatusText", false);
            config.saveToFile(configFile);
        }
        // Load the data
        boolean enabled = config.getBoolean("enabled", true);
        String serverUUID = config.getString("serverUUID");
        boolean logErrors = config.getBoolean("logFailedRequests", false);
        boolean logSentData = config.getBoolean("logSentData", false);
        boolean logResponseStatusText = config.getBoolean("logResponseStatusText", false);
        String platform;
        switch (runningPlatform) {
            case BUKKIT:
                platform = "bukkit";
                break;
            case BUNGEE:
                platform = "bungeecord";
                break;
            case VELOCITY:
                platform = "velocity";
                break;
            default:
                throw new IllegalStateException("Unsupported");
        }
        metricsBase = new MetricsBase(
                platform,
                serverUUID,
                serviceId,
                enabled,
                json -> {
                    if (ownerCtx != null) {
                        ScopedContext.runWith(ownerCtx, () -> appendPlatformData(json, runningPlatform));
                    } else {
                        appendPlatformData(json, runningPlatform);
                    }
                },
                json -> appendServiceData(json, pluginVersion),
                task -> {
                    if (ownerCtx != null) {
                        if (ownerCtx.isClosed()) {
                            return;
                        }
                        ExecutorKt.submit(false, false, 0, 0, r -> {
                            if (!ownerCtx.isClosed()) {
                                ScopedContext.runWith(ownerCtx, task);
                            }
                            return Unit.INSTANCE;
                        }, ownerCtx);
                    } else {
                        ExecutorKt.submit(false, false, 0, 0, r -> {
                            task.run();
                            return Unit.INSTANCE;
                        });
                    }
                },
                () -> ownerCtx == null || !ownerCtx.isClosed(),
                (message, error) -> {
                    if (ownerCtx != null) {
                        IOKt.warning(new Object[]{message}, ownerCtx);
                    } else {
                        IOKt.warning(message);
                    }
                },
                message -> {
                    if (ownerCtx != null) {
                        IOKt.info(new Object[]{message}, ownerCtx);
                    } else {
                        IOKt.info(message);
                    }
                },
                logErrors,
                logSentData,
                logResponseStatusText);
        if (ownerCtx != null) {
            ownerCtx.registerCloseable(metricsBase::shutdown);
        }
    }

    /**
     * Adds a custom chart.
     *
     * @param chart The chart to add.
     */
    public void addCustomChart(CustomChart chart) {
        if (metricsBase != null) {
            metricsBase.addCustomChart(chart);
        }
    }

    private void appendPlatformData(JsonBuilder builder, Platform platform) {
        builder.appendField("playerAmount", AdapterKt.onlinePlayers().size());
        builder.appendField("javaVersion", System.getProperty("java.version"));
        builder.appendField("osName", System.getProperty("os.name"));
        builder.appendField("osArch", System.getProperty("os.arch"));
        builder.appendField("osVersion", System.getProperty("os.version"));
        builder.appendField("coreCount", Runtime.getRuntime().availableProcessors());
        Map<String, Object> platformData = IOKt.getPlatformData();
        for (Map.Entry<String, Object> entry : platformData.entrySet()) {
            if (entry.getValue() instanceof Integer) {
                builder.appendField(entry.getKey(), (int) entry.getValue());
            } else {
                builder.appendField(entry.getKey(), entry.getValue().toString());
            }
        }
    }

    private void appendServiceData(JsonBuilder builder, String version) {
        builder.appendField("pluginVersion", version);
    }
}
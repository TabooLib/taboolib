package taboolib.platform;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;

import javax.net.ssl.HttpsURLConnection;
import java.io.*;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.zip.GZIPOutputStream;

/**
 * TabooLib 框架内置 bStats 上报器（共享单一守护调度器与配置缓存）。
 */
@SuppressWarnings({"WeakerAccess", "unused"})
public class BukkitMetrics {

    public static final int B_STATS_VERSION = 1;

    private static final String URL = "https://bStats.org/submitData/bukkit";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;

    // 全服共享单一守护调度器，避免 N 个 TabooLib 插件创建 N 条常驻非守护 bStats-Metrics 线程
    private static final Object SCHEDULER_LOCK = new Object();
    private static final ThreadFactory SHARED_THREAD_FACTORY = task -> {
        Thread thread = new Thread(task, "bStats-Metrics");
        thread.setDaemon(true);
        return thread;
    };
    private static ScheduledExecutorService sharedScheduler;
    private static int activeScheduledInstances = 0;

    private static volatile boolean logFailedRequests;
    private static volatile boolean logSentData;
    private static volatile boolean logResponseStatusText;
    private static volatile String serverUUID;
    private static volatile CachedConfig cachedConfig;

    private final Plugin plugin;
    private final int pluginId;
    private final String pluginName;
    private final String pluginVersion;
    private final boolean enabled;
    private final List<CustomChart> charts = new ArrayList<>();

    private ScheduledFuture<?> initialSubmitFuture;
    private ScheduledFuture<?> periodicSubmitFuture;
    private boolean holdsSchedulerLease;

    private static ScheduledExecutorService acquireSharedScheduler() {
        synchronized (SCHEDULER_LOCK) {
            if (sharedScheduler == null || sharedScheduler.isShutdown()) {
                sharedScheduler = Executors.newSingleThreadScheduledExecutor(SHARED_THREAD_FACTORY);
            }
            activeScheduledInstances++;
            return sharedScheduler;
        }
    }

    private static void releaseSharedScheduler() {
        synchronized (SCHEDULER_LOCK) {
            if (activeScheduledInstances > 0) {
                activeScheduledInstances--;
            }
            if (activeScheduledInstances == 0 && sharedScheduler != null) {
                sharedScheduler.shutdownNow();
                sharedScheduler = null;
            }
        }
    }

    private static void executeAsync(Runnable task) {
        ScheduledExecutorService exec;
        synchronized (SCHEDULER_LOCK) {
            exec = sharedScheduler;
        }
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.execute(task);
                return;
            } catch (Throwable ignored) {
            }
        }
        Thread thread = SHARED_THREAD_FACTORY.newThread(task);
        thread.start();
    }

    private static final class CachedConfig {
        final String path;
        final long lastModified;
        final long length;
        final boolean enabled;
        final String serverUuid;
        final boolean logFailedRequests;
        final boolean logSentData;
        final boolean logResponseStatusText;

        CachedConfig(String path, long lastModified, long length, boolean enabled, String serverUuid, boolean logFailedRequests, boolean logSentData, boolean logResponseStatusText) {
            this.path = path;
            this.lastModified = lastModified;
            this.length = length;
            this.enabled = enabled;
            this.serverUuid = serverUuid;
            this.logFailedRequests = logFailedRequests;
            this.logSentData = logSentData;
            this.logResponseStatusText = logResponseStatusText;
        }
    }

    private static CachedConfig loadOrGetConfig(File configFile) {
        String path = configFile.getAbsolutePath();
        long mtime = configFile.lastModified();
        long len = configFile.length();
        CachedConfig hit = cachedConfig;
        if (hit != null && len > 0L && hit.path.equals(path) && hit.lastModified == mtime && hit.length == len) {
            return hit;
        }
        synchronized (SCHEDULER_LOCK) {
            mtime = configFile.lastModified();
            len = configFile.length();
            hit = cachedConfig;
            if (hit != null && len > 0L && hit.path.equals(path) && hit.lastModified == mtime && hit.length == len) {
                return hit;
            }
            YamlConfiguration config = YamlConfiguration.loadConfiguration(configFile);
            if (!config.isSet("serverUuid")) {
                config.addDefault("enabled", true);
                config.addDefault("serverUuid", UUID.randomUUID().toString());
                config.addDefault("logFailedRequests", false);
                config.addDefault("logSentData", false);
                config.addDefault("logResponseStatusText", false);
                config.options().header(
                        "bStats collects some data for plugin authors like how many servers are using their plugins.\n" +
                                "To honor their work, you should not disable it.\n" +
                                "This has nearly no effect on the server performance!\n" +
                                "Check out https://bStats.org/ to learn more :)"
                ).copyDefaults(true);
                try {
                    config.save(configFile);
                } catch (IOException ignored) {
                }
            }
            CachedConfig fresh = new CachedConfig(
                    path,
                    configFile.lastModified(),
                    configFile.length(),
                    config.getBoolean("enabled", true),
                    config.getString("serverUuid"),
                    config.getBoolean("logFailedRequests", false),
                    config.getBoolean("logSentData", false),
                    config.getBoolean("logResponseStatusText", false)
            );
            cachedConfig = fresh;
            return fresh;
        }
    }

    public BukkitMetrics(Plugin plugin, String pluginName, int pluginId, String pluginVersion) {
        if (plugin == null) {
            throw new IllegalArgumentException("Plugin cannot be null!");
        }
        this.plugin = plugin;
        this.pluginId = pluginId;
        this.pluginName = pluginName;
        this.pluginVersion = pluginVersion;

        File bStatsFolder = new File(plugin.getDataFolder().getParentFile(), "bStats");
        File configFile = new File(bStatsFolder, "config.yml");
        CachedConfig cfg = loadOrGetConfig(configFile);

        enabled = cfg.enabled;
        serverUUID = cfg.serverUuid;
        logFailedRequests = cfg.logFailedRequests;
        logSentData = cfg.logSentData;
        logResponseStatusText = cfg.logResponseStatusText;

        if (enabled) {
            boolean found = false;
            for (Class<?> service : Bukkit.getServicesManager().getKnownServices()) {
                try {
                    service.getField("B_STATS_VERSION");
                    found = true;
                    break;
                } catch (NoSuchFieldException ignored) {
                }
            }
            Bukkit.getServicesManager().register(BukkitMetrics.class, this, plugin, ServicePriority.Normal);
            if (!found) {
                startSubmitting();
            }
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 取消本实例的 bStats 定时任务并注销服务，仅在全服最后一份调度租约释放时关闭共享守护线程。
     */
    public void shutdown() {
        cancelScheduledTasks();
        try {
            Bukkit.getServicesManager().unregister(this);
        } catch (Throwable ignored) {
        }
    }

    private void cancelScheduledTasks() {
        ScheduledFuture<?> f1;
        ScheduledFuture<?> f2;
        boolean release;
        synchronized (this) {
            f1 = initialSubmitFuture;
            f2 = periodicSubmitFuture;
            initialSubmitFuture = null;
            periodicSubmitFuture = null;
            release = holdsSchedulerLease;
            holdsSchedulerLease = false;
        }
        if (f1 != null) {
            f1.cancel(false);
        }
        if (f2 != null) {
            f2.cancel(false);
        }
        if (release) {
            releaseSharedScheduler();
        }
    }

    public void addCustomChart(CustomChart chart) {
        if (chart == null) {
            throw new IllegalArgumentException("Chart cannot be null!");
        }
        charts.add(chart);
    }

    private void startSubmitting() {
        final Runnable submitTask = () -> {
            if (!plugin.isEnabled()) {
                cancelScheduledTasks();
                return;
            }
            Bukkit.getScheduler().runTask(plugin, this::submitData);
        };
        long initialDelay = (long) (1000 * 60 * (3 + Math.random() * 3));
        long secondDelay = (long) (1000 * 60 * (Math.random() * 30));
        ScheduledExecutorService scheduler = acquireSharedScheduler();
        synchronized (this) {
            holdsSchedulerLease = true;
            initialSubmitFuture = scheduler.schedule(submitTask, initialDelay, TimeUnit.MILLISECONDS);
            periodicSubmitFuture = scheduler.scheduleAtFixedRate(submitTask, initialDelay + secondDelay, 1000 * 60 * 30, TimeUnit.MILLISECONDS);
        }
    }

    public JsonObject getPluginData() {
        JsonObject data = new JsonObject();
        data.addProperty("pluginName", pluginName);
        data.addProperty("id", pluginId);
        data.addProperty("pluginVersion", pluginVersion);
        JsonArray customCharts = new JsonArray();
        for (CustomChart customChart : charts) {
            JsonObject chart = customChart.getRequestJsonObject();
            if (chart != null) {
                customCharts.add(chart);
            }
        }
        data.add("customCharts", customCharts);
        return data;
    }

    private JsonObject getServerData() {
        JsonObject data = new JsonObject();
        data.addProperty("serverUUID", serverUUID);
        data.addProperty("playerAmount", Bukkit.getOnlinePlayers().size());
        data.addProperty("onlineMode", Bukkit.getOnlineMode() ? 1 : 0);
        data.addProperty("bukkitVersion", Bukkit.getVersion());
        data.addProperty("bukkitName", Bukkit.getName());
        data.addProperty("javaVersion", System.getProperty("java.version"));
        data.addProperty("osName", System.getProperty("os.name"));
        data.addProperty("osArch", System.getProperty("os.arch"));
        data.addProperty("osVersion", System.getProperty("os.version"));
        data.addProperty("coreCount", Runtime.getRuntime().availableProcessors());
        return data;
    }

    public void submitData() {
        final JsonObject data = getServerData();
        JsonArray pluginData = new JsonArray();
        for (Class<?> service : Bukkit.getServicesManager().getKnownServices()) {
            try {
                service.getField("B_STATS_VERSION");
                for (RegisteredServiceProvider<?> provider : Bukkit.getServicesManager().getRegistrations(service)) {
                    try {
                        Object payload = provider.getService().getMethod("getPluginData").invoke(provider.getProvider());
                        if (payload instanceof JsonObject) {
                            pluginData.add((JsonObject) payload);
                        }
                    } catch (NullPointerException | NoSuchMethodException | IllegalAccessException | InvocationTargetException ignored) {
                    }
                }
            } catch (NoSuchFieldException ignored) {
            }
        }
        data.add("plugins", pluginData);

        executeAsync(() -> {
            try {
                sendData(plugin, data);
            } catch (Exception e) {
                if (logFailedRequests) {
                    plugin.getLogger().log(Level.WARNING, "Could not submit plugin stats of " + plugin.getName(), e);
                }
            }
        });
    }

    private static void sendData(Plugin plugin, JsonObject data) throws Exception {
        if (data == null) {
            throw new IllegalArgumentException("Data cannot be null!");
        }
        if (Bukkit.isPrimaryThread()) {
            throw new IllegalAccessException("This method must not be called from the main thread!");
        }
        if (logSentData) {
            plugin.getLogger().info("Sending data to bStats: " + data);
        }
        HttpsURLConnection connection = (HttpsURLConnection) new URL(URL).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        byte[] compressedData = compress(data.toString());
        connection.setRequestMethod("POST");
        connection.addRequestProperty("Accept", "application/json");
        connection.addRequestProperty("Connection", "close");
        connection.addRequestProperty("Content-Encoding", "gzip");
        connection.addRequestProperty("Content-Length", String.valueOf(compressedData.length));
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("User-Agent", "MC-Server/" + B_STATS_VERSION);
        connection.setDoOutput(true);
        try (DataOutputStream outputStream = new DataOutputStream(connection.getOutputStream())) {
            outputStream.write(compressedData);
        }
        StringBuilder builder = new StringBuilder();
        try (BufferedReader bufferedReader = new BufferedReader(new InputStreamReader(connection.getInputStream()))) {
            String line;
            while ((line = bufferedReader.readLine()) != null) {
                builder.append(line);
            }
        }
        if (logResponseStatusText) {
            plugin.getLogger().info("Sent data to bStats and received response: " + builder);
        }
    }

    private static byte[] compress(final String str) throws IOException {
        if (str == null) {
            return null;
        }
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(outputStream)) {
            gzip.write(str.getBytes(StandardCharsets.UTF_8));
        }
        return outputStream.toByteArray();
    }

    public static abstract class CustomChart {

        final String chartId;

        CustomChart(String chartId) {
            if (chartId == null || chartId.isEmpty()) {
                throw new IllegalArgumentException("ChartId cannot be null or empty!");
            }
            this.chartId = chartId;
        }

        private JsonObject getRequestJsonObject() {
            JsonObject chart = new JsonObject();
            chart.addProperty("chartId", chartId);
            try {
                JsonObject data = getChartData();
                if (data == null) {
                    return null;
                }
                chart.add("data", data);
            } catch (Throwable t) {
                if (logFailedRequests) {
                    Bukkit.getLogger().log(Level.WARNING, "Failed to get data for custom chart with id " + chartId, t);
                }
                return null;
            }
            return chart;
        }

        protected abstract JsonObject getChartData() throws Exception;
    }

    public static class SimplePie extends CustomChart {

        private final Callable<String> callable;

        public SimplePie(String chartId, Callable<String> callable) {
            super(chartId);
            this.callable = callable;
        }

        @Override
        protected JsonObject getChartData() throws Exception {
            JsonObject data = new JsonObject();
            String value = callable.call();
            if (value == null || value.isEmpty()) {
                return null;
            }
            data.addProperty("value", value);
            return data;
        }
    }
}

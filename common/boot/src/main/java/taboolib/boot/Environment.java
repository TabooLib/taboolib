package taboolib.boot;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.util.Map;
import java.util.Properties;

/**
 * TabooLib 运行环境配置单源（纯 JDK 8+）：
 * 统一 {@code env.properties} 加载优先级、基础运行开关（开发/调试/版本禁用）以及默认仓库地址、本地目录与网络超时解析。
 */
public final class Environment {

    /** 插件 JAR 内 TabooLib 元数据目录前缀（{@value}）。 */
    public static final String META_INF_DIR = "META-INF/taboolib/";

    /** 插件内嵌环境配置文件路径（{@value}）。 */
    public static final String ENV_PATH = META_INF_DIR + "env.properties";

    /** 默认 Maven 中央镜像仓库 URL（{@value}）。 */
    public static final String DEFAULT_REPO_CENTRAL = "https://maven.aliyun.com/repository/central";

    /** 默认 TabooLib 发布仓库 URL（{@value}）。 */
    public static final String DEFAULT_REPO_TABOOLIB = "https://repo.tabooproject.org/repository/releases";

    /** 默认本地依赖缓存目录名（{@value}）。 */
    public static final String DEFAULT_FILE_LIBS = "libraries";

    /** 默认静态资源目录名（{@value}）。 */
    public static final String DEFAULT_FILE_ASSETS = "assets";

    /** 默认原生轻插件热拔插目录名（{@value}）。 */
    public static final String DEFAULT_FILE_LIGHT_PLUGINS = "light-plugins";

    /** 默认网络下载连接超时（毫秒）。 */
    public static final int DEFAULT_DOWNLOAD_CONNECT_TIMEOUT_MS = 15_000;

    /** 默认网络下载读取超时（毫秒）。 */
    public static final int DEFAULT_DOWNLOAD_READ_TIMEOUT_MS = 30_000;

    /** 当前运行中的 TabooLib 版本号（优先 {@code -Dtaboolib.version}，其次包清单实现版本，缺省 {@code "skip"}）。 */
    private static final String VERSION = resolveVersion();

    /** 懒加载的运行时 {@code env.properties} 快照（避免插件侧 {@link Launcher} 触发多余磁盘读取）。 */
    private static volatile Properties current;

    /** 当前进程快照的开发模式开关（在写入 {@link #current} 前发布）。 */
    private static boolean devMode;

    /** 当前进程快照的调试日志开关（在写入 {@link #current} 前发布）。 */
    private static boolean debugMode;

    /** 服务端处于跳过版本时是否自动禁用插件（默认 {@code true}）。 */
    private static boolean disableOnSkippedVersion;

    /** 服务端处于不支持版本时是否自动禁用插件（默认 {@code true}）。 */
    private static boolean disableOnUnsupportedVersion;

    /** 解析生效的资源目录路径（默认 {@value #DEFAULT_FILE_ASSETS}）。 */
    private static String fileAssets;

    /** 工具类禁止实例化。 */
    private Environment() {
    }

    /**
     * 返回当前运行时合并后的 {@code env.properties} 快照（首次访问时按当前类加载器与工作目录懒加载）。
     *
     * @return 运行时环境属性快照
     */
    public static Properties current() {
        Properties p = current;
        if (p == null) {
            p = initCurrent();
        }
        return p;
    }

    /**
     * 返回当前运行中的 TabooLib 版本号（优先 {@code -Dtaboolib.version}，其次 JAR 清单 {@code Implementation-Version}，缺省 {@code "skip"}）。
     *
     * @return TabooLib 版本号或 {@code "skip"}
     */
    public static String version() {
        return VERSION;
    }

    /**
     * 判断当前运行时快照是否处于开发模式。
     *
     * @return 处于开发模式时返回 {@code true}
     */
    public static boolean isDevMode() {
        current();
        return devMode;
    }

    /**
     * 判断给定环境配置是否启用了开发模式（优先显式 {@code taboolib-dev}，否则按版本号后缀 {@code -dev} 或 {@code -Dtaboolib.dev} 判定）。
     *
     * @param env 环境属性表（可为 {@code null}）
     * @return 处于开发模式时返回 {@code true}
     */
    public static boolean isDevMode(Properties env) {
        String explicit = env != null ? env.getProperty("taboolib-dev") : null;
        if (explicit != null) {
            return "true".equals(explicit);
        }
        return VERSION.endsWith("-dev") || "true".equals(System.getProperty("taboolib.dev", "false"));
    }

    /**
     * 判断当前运行时是否开启调试日志模式（开发模式自动开启，或通过 {@code debug} / {@code -Dtaboolib.debug} 开启）。
     *
     * @return 开启调试模式时返回 {@code true}
     */
    public static boolean isDebugMode() {
        current();
        return debugMode;
    }

    /**
     * 当服务端版本被跳过时是否自动禁用插件（{@code disable-on-skipped-version}，默认 {@code true}）。
     *
     * @return 自动禁用时返回 {@code true}
     */
    public static boolean isDisableOnSkippedVersion() {
        current();
        return disableOnSkippedVersion;
    }

    /**
     * 当服务端版本不受支持时是否自动禁用插件（{@code disable-on-unsupported-version}，默认 {@code true}）。
     *
     * @return 自动禁用时返回 {@code true}
     */
    public static boolean isDisableOnUnsupportedVersion() {
        current();
        return disableOnUnsupportedVersion;
    }

    /**
     * 返回当前生效的静态资源目录路径（{@code file-assets}，默认 {@value #DEFAULT_FILE_ASSETS}）。
     *
     * @return 资源目录路径
     */
    public static String fileAssets() {
        current();
        return fileAssets;
    }

    /**
     * 按优先级加载环境配置：插件内 {@value #ENV_PATH} → 工作目录 {@code env.properties}。
     *
     * @param loader 读取内嵌配置使用的类加载器（可为 {@code null}）
     * @return 合并后的属性表
     */
    public static Properties load(ClassLoader loader) {
        return load(loader, null);
    }

    /**
     * 按优先级加载环境配置：插件内 {@value #ENV_PATH} → 工作目录 {@code env.properties} → 调用方覆写。
     *
     * @param loader    读取内嵌配置使用的类加载器（可为 {@code null}）
     * @param overrides 调用方显式覆写键值表（可为 {@code null}）
     * @return 合并后的属性表
     */
    public static Properties load(ClassLoader loader, Map<String, String> overrides) {
        Properties props = new Properties();
        URL url = loader != null ? loader.getResource(ENV_PATH) : null;
        if (url != null) {
            try {
                URLConnection conn = url.openConnection();
                conn.setUseCaches(false);
                try (InputStream in = conn.getInputStream()) {
                    props.load(in);
                }
            } catch (IOException ignored) {
            }
        }
        File global = new File("env.properties");
        if (global.isFile()) {
            try (InputStream in = Files.newInputStream(global.toPath())) {
                props.load(in);
            } catch (IOException ignored) {
            }
        }
        if (overrides != null) {
            overrides.forEach((k, v) -> {
                if (k != null && v != null) {
                    props.setProperty(k, v);
                }
            });
        }
        return props;
    }

    /**
     * 解析中央仓库 URL（优先级：{@code env} 中的 {@code repo-central} → {@code -Dtaboolib.repo.central} → {@link #DEFAULT_REPO_CENTRAL}）。
     *
     * @param env 环境属性表（可为 {@code null}）
     * @return 生效的中央仓库地址
     */
    public static String repoCentral(Properties env) {
        String fallback = System.getProperty("taboolib.repo.central", DEFAULT_REPO_CENTRAL);
        return env != null ? env.getProperty("repo-central", fallback) : fallback;
    }

    /**
     * 解析 TabooLib 仓库 URL（优先级：{@code env} 中的 {@code repo-taboolib} → {@code -Dtaboolib.repo.self} → {@link #DEFAULT_REPO_TABOOLIB}）。
     *
     * @param env 环境属性表（可为 {@code null}）
     * @return 生效的 TabooLib 仓库地址
     */
    public static String repoTaboolib(Properties env) {
        String fallback = System.getProperty("taboolib.repo.self", DEFAULT_REPO_TABOOLIB);
        return env != null ? env.getProperty("repo-taboolib", fallback) : fallback;
    }

    /**
     * 解析本地依赖库目录路径（{@code file-libs}，默认 {@value #DEFAULT_FILE_LIBS}）。
     *
     * @param env 环境属性表（可为 {@code null}）
     * @return 本地库目录路径
     */
    public static String fileLibs(Properties env) {
        return env != null ? env.getProperty("file-libs", DEFAULT_FILE_LIBS) : DEFAULT_FILE_LIBS;
    }

    /**
     * 解析当前生效的原生轻插件目录路径（基于运行时快照与 {@code -Dtaboolib.light-plugins}）。
     *
     * @return 原生轻插件目录路径
     */
    public static String fileLightPlugins() {
        return fileLightPlugins(current());
    }

    /**
     * 解析原生轻插件目录路径（优先级：{@code -Dtaboolib.light-plugins} → {@code env} 中的 {@code file-light-plugins} → {@value #DEFAULT_FILE_LIGHT_PLUGINS}）。
     *
     * @param env 环境属性表（可为 {@code null}）
     * @return 原生轻插件目录路径
     */
    public static String fileLightPlugins(Properties env) {
        String sys = System.getProperty("taboolib.light-plugins");
        if (sys != null && !sys.trim().isEmpty()) {
            return sys.trim();
        }
        return env != null ? env.getProperty("file-light-plugins", DEFAULT_FILE_LIGHT_PLUGINS) : DEFAULT_FILE_LIGHT_PLUGINS;
    }

    /**
     * 解析当前生效的原生轻插件数据根目录配置（基于运行时快照与 {@code -Dtaboolib.light-plugins-data}）。
     * 未配置或为空时返回 {@code null}，表示沿用默认策略（与普通插件同级位于 {@code plugins/}）。
     *
     * @return 显式配置的数据根目录（支持 {@code "self"}、{@code "plugins"} 或具体路径），未配置时返回 {@code null}
     */
    public static String fileLightPluginsData() {
        return fileLightPluginsData(current());
    }

    /**
     * 解析原生轻插件数据根目录配置（优先级：{@code -Dtaboolib.light-plugins-data} → {@code env} 中的 {@code file-light-plugins-data} → {@code null}）。
     *
     * @param env 环境属性表（可为 {@code null}）
     * @return 去除首尾空白后的配置值，未配置或空白时返回 {@code null}
     */
    public static String fileLightPluginsData(Properties env) {
        String sys = System.getProperty("taboolib.light-plugins-data");
        if (sys != null && !sys.trim().isEmpty()) {
            return sys.trim();
        }
        if (env != null) {
            String prop = env.getProperty("file-light-plugins-data");
            if (prop != null && !prop.trim().isEmpty()) {
                return prop.trim();
            }
        }
        return null;
    }

    /**
     * 返回下载连接超时毫秒数（优先 {@code -Dtaboolib.download.connect-timeout}，默认 {@value #DEFAULT_DOWNLOAD_CONNECT_TIMEOUT_MS}）。
     *
     * @return 连接超时（毫秒）
     */
    public static int downloadConnectTimeoutMs() {
        return Integer.getInteger("taboolib.download.connect-timeout", DEFAULT_DOWNLOAD_CONNECT_TIMEOUT_MS);
    }

    /**
     * 返回下载读取超时毫秒数（优先 {@code -Dtaboolib.download.read-timeout}，默认 {@value #DEFAULT_DOWNLOAD_READ_TIMEOUT_MS}）。
     *
     * @return 读取超时（毫秒）
     */
    public static int downloadReadTimeoutMs() {
        return Integer.getInteger("taboolib.download.read-timeout", DEFAULT_DOWNLOAD_READ_TIMEOUT_MS);
    }

    private static synchronized Properties initCurrent() {
        Properties p = current;
        if (p != null) {
            return p;
        }
        p = load(Environment.class.getClassLoader());
        devMode = isDevMode(p);
        debugMode = devMode || "true".equals(p.getProperty("debug", System.getProperty("taboolib.debug", "false")));
        disableOnSkippedVersion = "true".equals(p.getProperty("disable-on-skipped-version", "true"));
        disableOnUnsupportedVersion = "true".equals(p.getProperty("disable-on-unsupported-version", "true"));
        fileAssets = p.getProperty("file-assets", DEFAULT_FILE_ASSETS);
        current = p;
        return p;
    }

    private static String resolveVersion() {
        String prop = System.getProperty("taboolib.version");
        if (prop != null && !prop.isEmpty()) {
            return prop;
        }
        Package pkg = Environment.class.getPackage();
        String impl = pkg != null ? pkg.getImplementationVersion() : null;
        return (impl != null && !impl.isEmpty()) ? impl : "skip";
    }
}

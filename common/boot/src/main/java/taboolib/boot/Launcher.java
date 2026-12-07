package taboolib.boot;

import taboolib.boot.MavenRepository.Artifact;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.JarURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * TabooLib 插件运行时启动入口（纯 JDK 8+，零 {@code :common:common-core} / ASM 编译依赖）。
 * <p>
 * 复用单源 {@link PluginManifest} 与 {@link Environment} 读取插件清单、环境配置及目录预扫最高版本，
 * 经 {@link MavenRepository} 拉取全服唯一共享 {@code :common:common-core} 装入 {@link ClassLoaderRegistry}，
 * 委托 {@code RuntimeLoader} 完成共享依赖层、框架核层与类加载路由的挂载，并返回可幂等关闭的 {@link Handle}。
 */
public final class Launcher {

    /**
     * 共享装配器层（{@code :common:common-core}）在 {@link ClassLoaderRegistry} 中的 ID 前缀。
     */
    private static final String LOADER_ID_PREFIX = "taboolib:loader:";

    /**
     * 共享核加载器入口类名。
     */
    private static final String LOADER_CLASS = "taboolib.loader.RuntimeLoader";

    /**
     * 挂载完成后的运行时句柄，持有解析出的插件元数据并负责幂等卸载。
     */
    public static final class Handle implements AutoCloseable {

        /**
         * 最终解析出的插件逻辑 ID。
         */
        public final String pluginId;

        /**
         * 最终解析出的插件业务根包名。
         */
        public final String pluginPackage;

        /**
         * 解析得到的插件源 JAR 文件（可能为 {@code null}）。
         */
        public final File jarFile;

        /**
         * 共享核返回的路由与层租约统一释放回调。
         */
        private final AutoCloseable detacher;

        /**
         * 当前插件持有的 {@code taboolib:loader:<series>} 共享租约。
         */
        private final ClassLoaderRegistry.Lease loaderLease;

        /**
         * 幂等关闭标记。
         */
        private final AtomicBoolean closed = new AtomicBoolean();

        /**
         * 构造运行时句柄。
         *
         * @param pluginId      插件 ID
         * @param pluginPackage 插件业务根包
         * @param jarFile       源 JAR 文件
         * @param detacher      共享核租约与路由卸载回调
         * @param loaderLease   loader 共享租约
         */
        Handle(String pluginId, String pluginPackage, File jarFile, AutoCloseable detacher, ClassLoaderRegistry.Lease loaderLease) {
            this.pluginId = pluginId;
            this.pluginPackage = pluginPackage;
            this.jarFile = jarFile;
            this.detacher = detacher;
            this.loaderLease = loaderLease;
        }

        /**
         * 幂等卸载类加载路由并释放所有共享类加载器租约。
         */
        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                closeQuietly(detacher);
                closeQuietly(loaderLease);
            }
        }
    }

    /**
     * 工具类禁止实例化。
     */
    private Launcher() {
    }

    /**
     * 启动并挂载 TabooLib 共享运行时（使用默认环境配置）。
     *
     * @param entry        插件入口类（用于定位插件 {@link ClassLoader} 与源 JAR）
     * @param selfJar      显式指定的插件 JAR（为 {@code null} 时从 {@code entry} 的 {@code CodeSource} 推导）
     * @param serverParent 服务端共享父加载器（作为共享层的 parent）
     * @param pluginId     期望的插件 ID（为空时回退清单声明或文件名）
     * @return 可关闭的运行时挂载句柄
     */
    public static Handle launch(Class<?> entry, File selfJar, ClassLoader serverParent, String pluginId) {
        return launch(entry, selfJar, serverParent, pluginId, null);
    }

    /**
     * 启动并挂载 TabooLib 共享运行时，允许调用方覆写环境属性（如 {@code core-jar}、{@code repo-taboolib} 等）。
     *
     * @param entry        插件入口类
     * @param selfJar      显式指定的插件 JAR（可为 {@code null}）
     * @param serverParent 服务端共享父加载器
     * @param pluginId     期望的插件 ID
     * @param overrides    额外环境属性覆盖表（可为 {@code null}）
     * @return 可关闭的运行时挂载句柄
     */
    public static Handle launch(Class<?> entry, File selfJar, ClassLoader serverParent, String pluginId, Map<String, String> overrides) {
        ClassLoader pluginCl = entry.getClassLoader();
        File pluginJar = resolveJar(entry, selfJar);
        File pluginsDir = pluginJar != null && pluginJar.getParentFile() != null ? pluginJar.getParentFile() : new File("plugins");
        Properties env = Environment.load(pluginCl, overrides);

        ClassLoaderRegistry.Lease loaderLease = null;
        AutoCloseable detacher = null;
        try {
            PluginManifest manifest = PluginManifest.loadSelf(pluginCl, pluginJar);
            String holder = nonBlank(pluginId, manifest.pluginId);

            loaderLease = ClassLoaderRegistry.acquire(loaderId(manifest.series), serverParent, holder);
            Class<?> loaderClass = ensureLoader(loaderLease, pluginsDir, manifest, env);

            Object[] res = (Object[]) loaderClass.getMethod("load", File.class, File.class, ClassLoader.class, ClassLoader.class, String.class, String.class, Properties.class).invoke(null, pluginJar, pluginsDir, pluginCl, serverParent, holder, entry.getName(), env);
            detacher = (AutoCloseable) res[0];
            return new Handle(nonBlank((String) res[1], holder), (String) res[2], pluginJar, detacher, loaderLease);
        } catch (Throwable ex) {
            Throwable root = ex;
            while (root instanceof InvocationTargetException && root.getCause() != null) {
                root = root.getCause();
            }
            closeQuietly(detacher);
            closeQuietly(loaderLease);
            if ("true".equals(env.getProperty("disable-when-primitive-loader-error"))) {
                System.err.println("[TabooLib] Failed to initialize shared runtime. Shutting down server.");
                root.printStackTrace();
                Runtime.getRuntime().halt(-1);
            }
            if (root instanceof RuntimeException) {
                throw (RuntimeException) root;
            }
            if (root instanceof Error) {
                throw (Error) root;
            }
            throw new IllegalStateException("Failed to launch TabooLib runtime for " + pluginId, root);
        }
    }

    /**
     * 确保目标 loader 共享加载器已装载 {@code RuntimeLoader}；尚未装载时拉取同系列最高版本的 {@code common-core} 并挂载。
     *
     * @param lease      loader 共享租约句柄
     * @param pluginsDir 服务端插件目录
     * @param self       当前插件清单
     * @param env        合并后的环境属性表
     * @return 已加载的 {@code taboolib.loader.RuntimeLoader} 类
     * @throws IOException            拉取或挂载 {@code common-core} JAR 失败时抛出
     * @throws ClassNotFoundException 挂载后仍无法找到加载器类时抛出
     */
    private static Class<?> ensureLoader(ClassLoaderRegistry.Lease lease, File pluginsDir, PluginManifest self, Properties env) throws IOException, ClassNotFoundException {
        synchronized (lease.loader()) {
            try {
                return Class.forName(LOADER_CLASS, true, lease.loader());
            } catch (ClassNotFoundException ignored) {
            }
            String explicit = nonBlank(env.getProperty("core-jar"), "");
            File jar;
            if (!explicit.isEmpty()) {
                jar = new File(explicit);
            } else {
                String ver = nonBlank(env.getProperty("core-version"), resolveCoreVersion(pluginsDir, self, env));
                String repo = Environment.repoTaboolib(env);
                File libDir = new File(Environment.fileLibs(env));
                int timeout = Environment.downloadReadTimeoutMs();
                jar = new MavenRepository(libDir, Collections.singletonList(repo), timeout).fetch(new Artifact("io.izzel.taboolib", "common-core", ver));
            }
            lease.addJar(jar);
            return Class.forName(LOADER_CLASS, true, lease.loader());
        }
    }

    /**
     * 联合预扫 {@code plugins/} 与轻插件目录，返回同系列共享模式插件中的最高 TabooLib 版本。
     *
     * @param pluginsDir 服务端插件目录
     * @param self       当前插件清单
     * @param env        合并后的环境属性表
     * @return 协商选出的最高版本号
     */
    private static String resolveCoreVersion(File pluginsDir, PluginManifest self, Properties env) {
        PluginManifest.MergedManifest merged = PluginManifest.getOrScan(pluginsDir, self.series, env);
        if (!merged.isEmpty() && PluginManifest.compareVersion(merged.version, merged.build, self.version, self.build) > 0) {
            return merged.version;
        }
        return self.version;
    }

    /**
     * 生成同系列共享装配器层的注册 ID（格式：{@code taboolib:loader:<series>}）。
     *
     * @param series 共享核大代系列标识
     * @return 归一化后的共享注册 ID
     */
    private static String loaderId(String series) {
        return LOADER_ID_PREFIX + series.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
    }

    /**
     * 解析插件源 JAR 文件：优先采用存在的 {@code explicit}，否则从 {@code entry} 类的 {@code CodeSource} 提取。
     *
     * @param entry    插件入口类
     * @param explicit 显式传入的 JAR 文件（可为 {@code null}）
     * @return 存在的插件源 JAR，无法定位时返回 {@code null}
     */
    private static File resolveJar(Class<?> entry, File explicit) {
        if (explicit != null && explicit.exists()) {
            return explicit;
        }
        try {
            URL loc = entry.getProtectionDomain().getCodeSource().getLocation();
            File f = "jar".equals(loc.getProtocol()) ? new File(((JarURLConnection) loc.openConnection()).getJarFileURL().toURI()) : new File(loc.toURI());
            return f.exists() ? f : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 返回去除首尾空白后的非空字符串，为空或全空白时回退默认值 {@code def}。
     *
     * @param s   原字符串
     * @param def 默认值
     * @return 有效字符串或 {@code def}
     */
    private static String nonBlank(String s, String def) {
        return s != null && !s.trim().isEmpty() ? s.trim() : def;
    }

    /**
     * 静默关闭可关闭对象，忽略所有异常。
     *
     * @param c 待关闭句柄（可为 {@code null}）
     */
    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}

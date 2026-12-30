package taboolib.boot;

import taboolib.boot.MavenRepository.Artifact;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 插件清单模型（{@value #MANIFEST_PATH}）与启动前目录预扫决议器（纯 JDK 8+ 单源实现）。
 *
 * <p>首次触发 {@link #getOrScan(File, String, Properties)} 时，会联合扫描 {@code plugins/} 与同级轻插件目录（默认 {@code light-plugins/}），
 * 按 {@link #series} 分组并在同系列共享模式插件间选出最高 TabooLib 版本（及 build 号）、最高 Kotlin / Coroutines 版本与模块并集；
 * 单插件读取通过 {@link #readCachedManifest(File, File, Properties)} 校验磁盘 JAR 长度与修改时间，热重载原地覆盖时自动失效重读。</p>
 */
public final class PluginManifest {

    /** 插件 JAR 内 TabooLib 清单的标准条目路径（{@code META-INF/taboolib/manifest.properties}）。 */
    public static final String MANIFEST_PATH = Environment.META_INF_DIR + "manifest.properties";

    /** 共享运行时模式标识值（{@code runtime-mode=shared}）。 */
    public static final String MODE_SHARED = "shared";

    /** 按插件目录与轻插件目录绝对路径缓存的预扫快照（避免启动阶段重复遍历磁盘 JAR）。 */
    private static final ConcurrentHashMap<String, DirScan> DIR_SCANS = new ConcurrentHashMap<>();

    /** {@code runtime-mode}：运行模式（小写），共享模式为 {@value #MODE_SHARED}，缺省 {@code legacy}；非共享模式不参与版本协商。 */
    public final String runtimeMode;

    /** {@code series}：共享核大代系列标识（如 {@code 6.5}），缺省由 {@link #version} 前两段推导，决定挂入 {@code taboolib:core:<series>}。 */
    public final String series;

    /** {@code version}：声明的 TabooLib 版本号（缺省 {@code 0.0.0}，不允许空白，支持预发布标签与 {@code +bN} 后缀）。 */
    public final String version;

    /** {@code build}：归一化后的非负构建号（显式字段优先，否则从 {@link #version} 的 {@code +bN}/{@code +N} 解析，缺省 {@code 0}）。 */
    public final int build;

    /** {@code kotlin}：声明的 Kotlin 标准库版本（缺省 {@code 1.8.22}，同系列共享 {@code DepPool} 取最高值）。 */
    public final String kotlinVersion;

    /** {@code kotlin-coroutines}：声明的 Kotlinx Coroutines 版本（缺省 {@code 1.7.3}，同系列共享 {@code DepPool} 取最高值）。 */
    public final String coroutinesVersion;

    /** {@code modules}：逗号分隔的 TabooLib 模块只读集合（缺省为空，同系列共享 {@code CorePool} 取并集）。 */
    public final Set<String> modules;

    /** {@code plugin-id}：插件逻辑标识（缺省回退源 JAR 文件名或 {@code unknown}）。 */
    public final String pluginId;

    /** 来源插件 JAR 文件，经类加载器流回退读取时可能为 {@code null}。 */
    public final File sourceJar;

    /** {@code plugin-package}：显式声明的插件业务根包；缺省为 {@code null}，由 {@link #resolvePackage(String)} 从入口类名剥离 {@code .boot} 推导。 */
    public final String pluginPackage;

    /** 源 JAR 解析时的最后修改时间戳（毫秒），无有效文件时为 {@code -1}，用于检测热重载覆盖。 */
    private final long sourceLastModified;

    /** 源 JAR 解析时的字节长度，无有效文件时为 {@code -1}，与 {@link #sourceLastModified} 联合判断缓存是否过期。 */
    private final long sourceLength;

    /**
     * 从已加载的 {@link Properties} 构造清单快照并记录源 JAR 文件指纹。
     *
     * @param props     解析自 {@value #MANIFEST_PATH} 的属性表
     * @param sourceJar 来源插件 JAR（经类加载器流回退读取时可为 {@code null}）
     * @throws IllegalArgumentException {@code version} 为空白时抛出
     */
    private PluginManifest(Properties props, File sourceJar) {
        String ver = props.getProperty("version", "0.0.0").trim();
        if (ver.isEmpty()) {
            throw new IllegalArgumentException("Version must not be blank");
        }
        String pkg = props.getProperty("plugin-package", "").trim();
        String ser = props.getProperty("series", "").trim();
        String pid = props.getProperty("plugin-id", "").trim();
        this.runtimeMode = props.getProperty("runtime-mode", "legacy").trim().toLowerCase();
        this.version = ver;
        this.build = Math.max(parseBuild(ver, props.getProperty("build", "0")), 0);
        this.series = ser.isEmpty() ? deriveSeries(ver) : ser;
        this.kotlinVersion = props.getProperty("kotlin", "1.8.22").trim();
        this.coroutinesVersion = props.getProperty("kotlin-coroutines", "1.7.3").trim();
        Set<String> mods = new LinkedHashSet<>();
        for (String s : props.getProperty("modules", "").split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) {
                mods.add(t);
            }
        }
        this.modules = mods.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(mods);
        this.pluginId = !pid.isEmpty() ? pid : (sourceJar != null ? sourceJar.getName() : "unknown");
        this.sourceJar = sourceJar;
        this.pluginPackage = pkg.isEmpty() ? null : pkg;
        boolean validFile = sourceJar != null && sourceJar.isFile();
        this.sourceLastModified = validFile ? sourceJar.lastModified() : -1L;
        this.sourceLength = validFile ? sourceJar.length() : -1L;
    }

    /**
     * 当前清单是否声明为共享运行时模式（{@code runtime-mode=shared}）。
     *
     * @return 为共享模式时返回 {@code true}
     */
    public boolean isSharedMode() {
        return MODE_SHARED.equals(runtimeMode);
    }

    /**
     * 校验给定磁盘文件是否与本清单解析时的长度和修改时间一致。
     *
     * @param jarFile 待比对的磁盘 JAR 文件
     * @return 文件仍存在且长度、修改时间均未变化时返回 {@code true}
     */
    private boolean matchesFile(File jarFile) {
        return jarFile != null && jarFile.isFile() && sourceLength >= 0L && jarFile.length() == sourceLength && jarFile.lastModified() == sourceLastModified;
    }

    /**
     * 读取单个插件 JAR 内的 {@value #MANIFEST_PATH}。
     * 文件不存在、不是合法 ZIP、缺少清单条目或字段非法时返回 {@code null}（不抛异常，便于目录预扫跳过非 TabooLib 插件）。
     *
     * @param jarFile 待读取的插件 JAR 文件
     * @return 解析成功的清单实例，不可读或非 TabooLib 清单时返回 {@code null}
     */
    public static PluginManifest readManifest(File jarFile) {
        if (jarFile == null || !jarFile.isFile()) return null;
        try (ZipFile zip = new ZipFile(jarFile)) {
            ZipEntry entry = zip.getEntry(MANIFEST_PATH);
            if (entry == null) return null;
            Properties props = new Properties();
            try (InputStream in = zip.getInputStream(entry)) {
                props.load(in);
            }
            return new PluginManifest(props, jarFile);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 仅读取当前插件自身的 {@value #MANIFEST_PATH}（不触发目录扫描）：优先直读源 JAR，失败时回退插件类加载器资源流。
     *
     * @param pluginCl  插件类加载器
     * @param pluginJar 插件源 JAR 文件（可为 {@code null}）
     * @return 解析得到的插件清单
     * @throws IOException           从类加载器读取清单资源流失败时抛出
     * @throws IllegalStateException JAR 与类加载器中均未找到清单时抛出
     */
    public static PluginManifest loadSelf(ClassLoader pluginCl, File pluginJar) throws IOException {
        PluginManifest fromJar = readManifest(pluginJar);
        if (fromJar != null) return fromJar;
        if (pluginCl != null) {
            try (InputStream in = pluginCl.getResourceAsStream(MANIFEST_PATH)) {
                if (in != null) {
                    Properties props = new Properties();
                    props.load(in);
                    return new PluginManifest(props, pluginJar);
                }
            }
        }
        throw new IllegalStateException("Missing " + MANIFEST_PATH + " for TabooLib shared plugin");
    }

    /**
     * 复用 Pre-scan 已解析的插件清单；若磁盘 JAR 的长度或修改时间已变更（热重载原地覆盖），自动重新读取并刷新缓存。
     *
     * @param pluginsDir 服务端插件目录
     * @param pluginJar  当前插件源 JAR 文件
     * @return 解析或缓存命中的插件清单，无法读取时返回 {@code null}
     */
    public static PluginManifest readCachedManifest(File pluginsDir, File pluginJar) {
        return readCachedManifest(pluginsDir, pluginJar, null);
    }

    /**
     * 复用 Pre-scan 已解析的插件清单；若磁盘 JAR 的长度或修改时间已变更（热重载原地覆盖），自动重新读取并刷新缓存。
     *
     * @param pluginsDir 服务端插件目录
     * @param pluginJar  当前插件源 JAR 文件
     * @param env        环境属性表（用于解析轻插件目录，可为 {@code null}）
     * @return 解析或缓存命中的插件清单，无法读取时返回 {@code null}
     */
    public static PluginManifest readCachedManifest(File pluginsDir, File pluginJar, Properties env) {
        if (pluginsDir == null || !pluginsDir.isDirectory() || pluginJar == null) {
            return readManifest(pluginJar);
        }
        DirScan scan = getOrScanDir(pluginsDir, env);
        String key = pluginJar.getAbsolutePath();
        PluginManifest hit = scan.byPath.get(key);
        if (hit != null && hit.matchesFile(pluginJar)) {
            return hit;
        }
        PluginManifest fresh = readManifest(pluginJar);
        if (fresh != null && scan != DirScan.EMPTY) {
            scan.byPath.put(key, fresh);
        }
        return fresh;
    }

    /**
     * 优先复用已缓存的插件清单，缺失时回退从插件类加载器读取 {@value #MANIFEST_PATH}。
     *
     * @param pluginsDir 服务端插件目录
     * @param pluginCl   插件类加载器
     * @param pluginJar  插件源 JAR 文件
     * @return 解析得到的插件清单
     * @throws IOException           从类加载器读取清单资源流失败时抛出
     * @throws IllegalStateException JAR 与类加载器中均未找到清单时抛出
     */
    public static PluginManifest load(File pluginsDir, ClassLoader pluginCl, File pluginJar) throws IOException {
        return load(pluginsDir, pluginCl, pluginJar, null);
    }

    /**
     * 优先复用已缓存的插件清单，缺失时回退从插件类加载器读取 {@value #MANIFEST_PATH}。
     *
     * @param pluginsDir 服务端插件目录
     * @param pluginCl   插件类加载器
     * @param pluginJar  插件源 JAR 文件
     * @param env        环境属性表（可为 {@code null}）
     * @return 解析得到的插件清单
     * @throws IOException           从类加载器读取清单资源流失败时抛出
     * @throws IllegalStateException JAR 与类加载器中均未找到清单时抛出
     */
    public static PluginManifest load(File pluginsDir, ClassLoader pluginCl, File pluginJar, Properties env) throws IOException {
        PluginManifest fromJar = readCachedManifest(pluginsDir, pluginJar, env);
        if (fromJar != null) return fromJar;
        return loadSelf(pluginCl, null);
    }

    /**
     * 解析插件业务根包：优先取清单显式声明的 {@link #pluginPackage}，否则从入口类名剥离类名及 {@code .boot} 壳包后缀推导。
     *
     * @param entryClassName 插件入口类全限定名
     * @return 解析得到的业务根包名（无法推导时返回空串）
     */
    public String resolvePackage(String entryClassName) {
        if (pluginPackage != null) return pluginPackage;
        if (entryClassName == null) return "";
        int idx = entryClassName.lastIndexOf('.');
        String pkg = idx > 0 ? entryClassName.substring(0, idx) : "";
        return pkg.endsWith(".boot") ? pkg.substring(0, pkg.length() - ".boot".length()) : pkg;
    }

    /**
     * 获取（或首次触发）指定插件目录及关联轻插件目录的共享核版本与模块合并清单。
     *
     * @param pluginsDir 服务端插件目录（如 {@code plugins/}）
     * @param series     目标系列标识（如 {@code 6.5}）；为空时聚合全部共享模式插件
     * @return 合并后的 {@link MergedManifest}，无匹配共享模式插件时返回 {@link MergedManifest#EMPTY}
     */
    public static MergedManifest getOrScan(File pluginsDir, String series) {
        return getOrScan(pluginsDir, series, null);
    }

    /**
     * 获取（或首次触发）指定插件目录及关联轻插件目录的共享核版本与模块合并清单。
     *
     * @param pluginsDir 服务端插件目录（如 {@code plugins/}）
     * @param series     目标系列标识（如 {@code 6.5}）；为空时聚合全部共享模式插件
     * @param env        环境属性表（用于解析轻插件目录，可为 {@code null}）
     * @return 合并后的 {@link MergedManifest}，无匹配共享模式插件时返回 {@link MergedManifest#EMPTY}
     */
    public static MergedManifest getOrScan(File pluginsDir, String series, Properties env) {
        if (pluginsDir == null || !pluginsDir.isDirectory()) return MergedManifest.EMPTY;
        DirScan scan = getOrScanDir(pluginsDir, env);
        if (series == null || series.isEmpty()) {
            return merge(scan.byPath.values(), false);
        }
        return scan.mergedBySeries.getOrDefault(series, MergedManifest.EMPTY);
    }

    /**
     * 对一组插件清单执行版本与模块合并（自动忽略非 {@link #isSharedMode()} 插件）：
     * 选出最高 TabooLib {@code version + build}、最高 {@code kotlin} / {@code kotlin-coroutines} 版本以及所有 {@code modules} 并集。
     *
     * @param manifests 候选插件清单集合
     * @param preferDev 开发模式下优先选择带 {@code -dev} 标记的版本
     * @return 合并后的清单；集合中不存在共享模式清单时返回 {@link MergedManifest#EMPTY}
     */
    public static MergedManifest merge(Collection<PluginManifest> manifests, boolean preferDev) {
        String bestVer = null, bestKotlin = null, bestCoroutines = null;
        int bestBuild = 0;
        Set<String> modules = new LinkedHashSet<>();
        for (PluginManifest m : manifests) {
            if (!m.isSharedMode()) continue;
            boolean dev = m.version.contains("-dev");
            if (!preferDev && dev) continue;
            if (bestVer == null || (preferDev && dev && !bestVer.contains("-dev")) || ((!preferDev || dev == bestVer.contains("-dev")) && compareVersion(m.version, m.build, bestVer, bestBuild) > 0)) {
                bestVer = m.version;
                bestBuild = m.build;
            }
            modules.addAll(m.modules);
            if (isPresent(m.kotlinVersion) && (bestKotlin == null || compareVersion(m.kotlinVersion, 0, bestKotlin, 0) > 0)) {
                bestKotlin = m.kotlinVersion;
            }
            if (isPresent(m.coroutinesVersion) && (bestCoroutines == null || compareVersion(m.coroutinesVersion, 0, bestCoroutines, 0) > 0)) {
                bestCoroutines = m.coroutinesVersion;
            }
        }
        return bestVer == null ? MergedManifest.EMPTY : new MergedManifest(bestVer, bestBuild, bestKotlin, bestCoroutines, modules);
    }

    /**
     * 清空目录预扫缓存（仅供测试重置环境使用）。
     */
    public static void clearCache() {
        DIR_SCANS.clear();
    }

    /**
     * 获取或首次执行指定插件目录（及关联轻插件目录）的联合扫描，按 {@link #series} 分组计算合并清单并缓存。
     *
     * @param pluginsDir 服务端插件目录
     * @param env        环境属性表（可为 {@code null}）
     * @return 目录扫描快照，未发现任何 JAR 时返回 {@link DirScan#EMPTY}
     */
    private static DirScan getOrScanDir(File pluginsDir, Properties env) {
        File lightDir = resolveLightPluginsDir(pluginsDir, env);
        String cacheKey = pluginsDir.getAbsolutePath() + "|" + (lightDir != null ? lightDir.getAbsolutePath() : "");
        return DIR_SCANS.computeIfAbsent(cacheKey, k -> {
            List<File> jars = new ArrayList<>();
            collectJars(pluginsDir, jars);
            if (lightDir != null && !lightDir.equals(pluginsDir)) {
                collectJars(lightDir, jars);
            }
            if (jars.isEmpty()) return DirScan.EMPTY;
            Map<String, PluginManifest> byPath = new ConcurrentHashMap<>();
            Map<String, List<PluginManifest>> grouped = new LinkedHashMap<>();
            for (File jar : jars) {
                PluginManifest m = readManifest(jar);
                if (m == null) continue;
                byPath.put(jar.getAbsolutePath(), m);
                if (m.isSharedMode()) {
                    grouped.computeIfAbsent(m.series, s -> new ArrayList<>()).add(m);
                }
            }
            Map<String, MergedManifest> merged = new LinkedHashMap<>();
            boolean preferDev = Environment.isDevMode(env);
            grouped.forEach((s, list) -> merged.put(s, merge(list, preferDev)));
            return new DirScan(byPath, merged);
        });
    }

    /**
     * 收集指定目录下全部非隐藏（不以 {@code .} 开头）的普通 {@code .jar} 文件。
     *
     * @param dir 待遍历目录
     * @param out 收集结果输出列表
     */
    private static void collectJars(File dir, List<File> out) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles((d, name) -> !name.startsWith(".") && name.endsWith(".jar"));
        if (files == null) return;
        for (File f : files) {
            if (f.isFile()) {
                out.add(f);
            }
        }
    }

    /**
     * 解析关联的轻插件目录路径（读取 {@code file-light-plugins} 配置）：
     * 绝对路径直接使用；相对路径优先按 {@code pluginsDir} 的父目录（服务端根目录）解析，不存在时回退当前工作目录。
     *
     * @param pluginsDir 服务端 {@code plugins/} 目录
     * @param env        环境属性表（为 {@code null} 时按工作目录 {@code env.properties} 与系统属性解析）
     * @return 存在的轻插件目录，不存在时返回 {@code null}
     */
    private static File resolveLightPluginsDir(File pluginsDir, Properties env) {
        String configured = Environment.fileLightPlugins(env != null ? env : Environment.load(null));
        File f = new File(configured);
        if (f.isAbsolute()) {
            return f.isDirectory() ? f : null;
        }
        File parent = pluginsDir.getParentFile();
        File relativeToServer = parent != null ? new File(parent, configured) : f;
        if (relativeToServer.isDirectory()) {
            return relativeToServer;
        }
        return f.isDirectory() ? f : null;
    }

    /**
     * 比较两个 TabooLib 版本（及构建号）：
     * 先按 {@link Artifact#compareVersion(String, String)} 比较剥离 {@code +} 构建后缀后的语义版本号，
     * 相等时再比较构建号（正整数显式参数优先，否则从 {@code +bN}/{@code +N} 解析）。
     *
     * @param v1     左侧版本号
     * @param build1 左侧显式构建号（{@code <= 0} 时尝试从 {@code v1} 解析）
     * @param v2     右侧版本号
     * @param build2 右侧显式构建号（{@code <= 0} 时尝试从 {@code v2} 解析）
     * @return 负数表示 {@code v1 < v2}，{@code 0} 表示相等，正数表示 {@code v1 > v2}
     */
    public static int compareVersion(String v1, int build1, String v2, int build2) {
        String s1 = stripBuild(v1);
        String s2 = stripBuild(v2);
        String h1 = hashBase(s1);
        String h2 = hashBase(s2);
        boolean bothHash = h1 != null && h2 != null;
        int cmp = Artifact.compareVersion(bothHash ? h1 : s1, bothHash ? h2 : s2);
        if (cmp != 0) return cmp;
        int b1 = build1 > 0 ? build1 : parseBuild(v1, "0");
        int b2 = build2 > 0 ? build2 : parseBuild(v2, "0");
        cmp = Integer.compare(b1, b2);
        return cmp != 0 || !bothHash || s1.equals(s2) ? cmp : Artifact.compareVersion(s1, s2);
    }

    /**
     * 若版本号形如 {@code <base>-<7 位十六进制提交号>} 则返回 {@code <base>}，否则返回 {@code null}。
     */
    private static String hashBase(String s) {
        int dash = s.lastIndexOf('-');
        if (dash <= 0 || s.length() - dash != 8) return null;
        for (int i = dash + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) return null;
        }
        return s.substring(0, dash);
    }

    /**
     * 从版本号提取前两段主次数字作为默认共享核系列标识（例如 {@code 6.5.0-alpha1} → {@code 6.5}）。
     *
     * @param version 版本号原文
     * @return {@code major.minor} 格式的系列标识
     */
    private static String deriveSeries(String version) {
        String[] parts = stripBuild(version).split("\\.");
        return parseLeadingInt(parts.length > 0 ? parts[0] : null) + "." + parseLeadingInt(parts.length > 1 ? parts[1] : null);
    }

    /**
     * 解析构建号：优先采用正整数显式值 {@code explicitBuild}，否则从 {@code version} 的 {@code +bN} / {@code +N} 后缀提取。
     *
     * @param version       版本号原文
     * @param explicitBuild 清单中显式声明的 {@code build} 字符串
     * @return 解析得到的非负构建号，缺失或非法时返回 {@code 0}
     */
    private static int parseBuild(String version, String explicitBuild) {
        int b = parseLeadingInt(explicitBuild);
        if (b > 0) return b;
        int plus = version != null ? version.indexOf('+') : -1;
        if (plus < 0 || plus + 1 >= version.length()) return 0;
        String meta = version.substring(plus + 1);
        return parseLeadingInt((meta.startsWith("b") || meta.startsWith("B")) ? meta.substring(1) : meta);
    }

    /**
     * 解析字符串前导十进制无符号整数（遇到首个非数字字符即停止）。
     *
     * @param raw 原始字符串
     * @return 前导整数值，无前导数字或为 {@code null} 时返回 {@code 0}
     */
    private static int parseLeadingInt(String raw) {
        if (raw == null) return 0;
        String s = raw.trim();
        int n = 0;
        for (int i = 0; i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9'; i++) {
            n = n * 10 + (s.charAt(i) - '0');
        }
        return n;
    }

    /**
     * 剥离版本号中 {@code +} 及其后的构建元数据后缀。
     *
     * @param v 版本号原文
     * @return 不含 {@code +} 后缀的纯语义版本串，{@code null} 时返回空串
     */
    private static String stripBuild(String v) {
        if (v == null) return "";
        int plus = v.indexOf('+');
        return plus >= 0 ? v.substring(0, plus) : v;
    }

    /**
     * 判断版本配置值是否有效（非 {@code null}、非空且不为字面量 {@code "null"}）。
     *
     * @param v 待检查的配置值
     * @return 有效时返回 {@code true}
     */
    private static boolean isPresent(String v) {
        return v != null && !v.isEmpty() && !"null".equalsIgnoreCase(v);
    }

    /**
     * 单次目录预扫的缓存快照：保存所有已解析清单（按 JAR 绝对路径索引）及各 {@link #series} 的合并清单。
     */
    private static final class DirScan {
        /** 空扫描快照哨兵。 */
        static final DirScan EMPTY = new DirScan(Collections.emptyMap(), Collections.emptyMap());
        /** 按 JAR 绝对路径索引的清单缓存表（支持热重载单条刷新）。 */
        final Map<String, PluginManifest> byPath;
        /** 按 {@link #series} 索引的同系列全服合并清单表。 */
        final Map<String, MergedManifest> mergedBySeries;

        /**
         * 构造目录预扫快照。
         *
         * @param byPath         按 JAR 绝对路径索引的清单表
         * @param mergedBySeries 按系列索引的合并清单表
         */
        DirScan(Map<String, PluginManifest> byPath, Map<String, MergedManifest> mergedBySeries) {
            this.byPath = byPath;
            this.mergedBySeries = mergedBySeries;
        }
    }

    /**
     * 同系列全部共享模式插件经 {@link #merge(Collection, boolean)} 合并后的版本最大值与模块并集（不可变值对象）。
     */
    public static final class MergedManifest {

        /** 空合并清单哨兵（未扫描到任何共享模式插件）。 */
        public static final MergedManifest EMPTY = new MergedManifest(null, 0, null, null, Collections.emptySet());

        /** 合并选出的最高 TabooLib 版本号；空清单时为 {@code null}。 */
        public final String version;

        /** 与 {@link #version} 对应的最高构建号。 */
        public final int build;

        /** 合并选出的最高 Kotlin 版本号；无有效声明时为 {@code null}。 */
        public final String kotlinVersion;

        /** 合并选出的最高 Kotlinx Coroutines 版本号；无有效声明时为 {@code null}。 */
        public final String coroutinesVersion;

        /** 全服同系列共享模式插件（含轻插件）声明的 TabooLib 模块只读并集。 */
        public final Set<String> modules;

        /**
         * 构造合并清单值对象并防御性拷贝模块集合为保序只读集合。
         *
         * @param version           最高 TabooLib 版本号
         * @param build             最高构建号
         * @param kotlinVersion     最高 Kotlin 版本号
         * @param coroutinesVersion 最高 Kotlinx Coroutines 版本号
         * @param modules           模块并集
         */
        MergedManifest(String version, int build, String kotlinVersion, String coroutinesVersion, Set<String> modules) {
            this.version = version;
            this.build = build;
            this.kotlinVersion = kotlinVersion;
            this.coroutinesVersion = coroutinesVersion;
            this.modules = Collections.unmodifiableSet(new LinkedHashSet<>(modules));
        }

        /**
         * 当前合并清单是否为空（即未发现任何共享模式插件）。
         *
         * @return 为空清单时返回 {@code true}
         */
        public boolean isEmpty() {
            return version == null;
        }
    }
}

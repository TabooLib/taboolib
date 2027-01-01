package taboolib.loader;

import taboolib.boot.Environment;
import taboolib.boot.MavenRepository;
import taboolib.boot.MavenRepository.Artifact;
import taboolib.boot.PluginManifest;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Predicate;
import java.util.zip.ZipFile;

/**
 * 框架模块与底层底座依赖加载器：
 * 直接托管 4 组必选底座依赖（Kotlin / Coroutines / Reflex+Analyser / ASM 9）、固定 {@code taboolib.deps.*} 改包表，
 * 并按 {@code CORE_MODULES} 与插件清单声明的 {@code modules} 并发下载与维护重定位磁盘缓存
 * （纯磁盘准备，不修改宿主 {@code ClassLoader}）。
 */
public final class ModuleLoader {

    /** TabooLib 共享框架根包名（{@value}）。 */
    public static final String ROOT_PACKAGE = "taboolib";

    /** 底座共享依赖重定位目标点分根包（{@value}）。 */
    public static final String DEPS_PACKAGE = ROOT_PACKAGE + ".deps";

    /** 底座共享依赖重定位目标斜杠根包（{@value}）。 */
    public static final String DEPS_PACKAGE_SLASH = ROOT_PACKAGE + "/deps";

    /** 插件 JAR 内 TabooLib 元数据目录前缀（{@value}）。 */
    public static final String META_INF_DIR = Environment.META_INF_DIR;

    /** TabooLib 框架模块 Maven 组织 ID（{@value}）。 */
    public static final String GROUP_TABOOLIB = "io.izzel.taboolib";

    /** 内置托管的 Reflex 与 Analyser 版本号。 */
    public static final String REFLEX_VERSION = "1.2.10";

    /** 内置托管的 OW2 ASM 9 版本号。 */
    public static final String ASM_VERSION = "9.8";

    /** 无论插件清单是否显式声明，均默认随共享框架核一同挂载的核心基础模块列表。 */
    public static final List<String> CORE_MODULES = Collections.unmodifiableList(Arrays.asList(
            "common-core",
            "common-dev",
            "common-legacy-api",
            "common-light-plugin",
            "common-platform-api",
            "common-util"
    ));

    /**
     * 除 Kotlin 与 Coroutines 外固定挂载至共享底座池的引导依赖坐标表，
     * 每项按 {@code {group, artifact, version, repoKey}} 排列（Reflex / Analyser / ASM 9）。
     */
    public static final String[][] BOOTSTRAP_DEPS = {
            {"org.tabooproject.reflex", "reflex", REFLEX_VERSION, "taboolib"},
            {"org.tabooproject.reflex", "analyser", REFLEX_VERSION, "taboolib"},
            {"org.ow2.asm", "asm", ASM_VERSION, "central"},
            // 与 6.3 PrimitiveLoader 对齐挂载 ASM 全家：asm-commons 依赖 tree API，incision 织入直接使用
            // ClassNode / MethodNode（asm-tree）与 Analyzer 校验（asm-analysis），诊断输出使用 asm-util。
            // 缺失任一会在运行期 NoClassDefFoundError: taboolib/deps/org/objectweb/asm/tree/...。
            {"org.ow2.asm", "asm-tree", ASM_VERSION, "central"},
            {"org.ow2.asm", "asm-analysis", ASM_VERSION, "central"},
            {"org.ow2.asm", "asm-commons", ASM_VERSION, "central"},
            {"org.ow2.asm", "asm-util", ASM_VERSION, "central"}
    };

    /**
     * 固定共享依赖斜杠重定位映射表（按源前缀长度降序，仅包含底座 4 组库）。
     */
    public static final Map<String, String> DEPS_RELOCATION_MAP = buildDepsRelocationMap();

    /** Kotlin 标准库 Maven 组织 ID。 */
    private static final String GROUP_KOTLIN = "org.jetbrains.kotlin";

    /** Kotlin 协程库 Maven 组织 ID。 */
    private static final String GROUP_KOTLINX = "org.jetbrains.kotlinx";

    /** 底座依赖重定位磁盘缓存指纹盐值（规则变更时递增以自动失效旧缓存）。 */
    private static final String DEPS_CACHE_SALT = "deps-v1";

    /** 框架核模块重定位磁盘缓存指纹盐值（规则变更时递增以自动失效旧缓存）。 */
    private static final String CORE_CACHE_SALT = "core-v1";

    /** 按 {@code libraryDir|repo} 复用的 {@link MavenRepository} 客户端缓存。 */
    private static final ConcurrentHashMap<String, MavenRepository> CLIENTS = new ConcurrentHashMap<>();

    /** 原始 JAR 文件指纹到 SHA-1 摘要的内存缓存（避免温启动重复读取磁盘计算摘要）。 */
    private static final ConcurrentHashMap<String, String> SOURCE_DIGESTS = new ConcurrentHashMap<>();

    /** 工具类禁止实例化。 */
    private ModuleLoader() {
    }

    /**
     * 构建按源前缀长度降序排列的底座依赖斜杠重定位映射表。
     *
     * @return 不可变重定位规则映射
     */
    private static Map<String, String> buildDepsRelocationMap() {
        String base = DEPS_PACKAGE_SLASH + "/";
        Map<String, String> m = new LinkedHashMap<>();
        m.put("taboolib/library/reflex/", base + "org/tabooproject/reflex/");
        m.put("kotlinx/coroutines/", base + "kotlinx/coroutines/");
        m.put("org/objectweb/asm9/", base + "org/objectweb/asm/");
        m.put("org/objectweb/asm/", base + "org/objectweb/asm/");
        m.put("org/tabooproject/", base + "org/tabooproject/");
        m.put("kotlin/", base + "kotlin/");
        return Collections.unmodifiableMap(m);
    }

    /**
     * 模块拉取与重定位磁盘缓存配置。
     */
    public static final class Config {

        /** 中央仓库 URL（拉取 Kotlin / Coroutines / ASM）。 */
        public final String repoCentral;

        /** TabooLib 仓库 URL（拉取框架模块及 Reflex / Analyser）。 */
        public final String repoTaboolib;

        /** 原始 Maven 依赖本地存储目录（默认 {@code libraries}）。 */
        public final File libraryDir;

        /** 重定位后共享缓存 JAR 目录（默认 {@code cache/taboolib}）。 */
        public final File cacheDir;

        /** 是否处于开发模式（{@code dev-mode}）。 */
        public final boolean devMode;

        /** 开发模式下是否强制重新下载与重定位 TabooLib 模块（{@code force-download-in-dev}）。 */
        public final boolean forceDownloadInDev;

        /**
         * 构造模块加载配置。
         *
         * @param repoCentral        中央仓库地址
         * @param repoTaboolib       TabooLib 仓库地址
         * @param libraryDir         本地库目录
         * @param cacheDir           重定位缓存目录
         * @param devMode            是否启用开发模式
         * @param forceDownloadInDev 开发模式下是否强制重下与重定位
         */
        public Config(String repoCentral, String repoTaboolib, File libraryDir, File cacheDir, boolean devMode, boolean forceDownloadInDev) {
            this.repoCentral = repoCentral;
            this.repoTaboolib = repoTaboolib;
            this.libraryDir = libraryDir;
            this.cacheDir = cacheDir;
            this.devMode = devMode;
            this.forceDownloadInDev = forceDownloadInDev;
        }

        /**
         * 直接复用 {@code Launcher} 已加载的 {@code env}，仅在无外部配置时才读取 {@code env.properties}。
         *
         * @param env            外部传入的环境属性表（可为 {@code null} 或空）
         * @param fallbackLoader 回退读取 {@code env.properties} 时使用的类加载器
         * @return 解析得到的模块加载配置
         */
        public static Config fromProperties(Properties env, ClassLoader fallbackLoader) {
            Properties props = (env != null && !env.isEmpty()) ? env : Environment.load(fallbackLoader);
            return new Config(Environment.repoCentral(props), Environment.repoTaboolib(props), new File(Environment.fileLibs(props)), new File(props.getProperty("cache-dir", "cache/" + ROOT_PACKAGE)), Environment.isDevMode(props), "true".equals(props.getProperty("force-download-in-dev", "true")));
        }
    }

    /**
     * 磁盘就绪的共享层待挂载产物清单（由 {@link #prepare} 产出并交付 {@link RuntimeLayers.Session#commit}）。
     */
    public static final class Prepared {

        /** 尚未挂载至 {@code DepsLayer}、已完成重定位的底座依赖 JAR 映射（构件 ID → 缓存文件）。 */
        public final Map<String, File> depJars;

        /** 尚未挂载至 {@code CoreLayer}、已完成重定位的框架模块 JAR 映射（模块名 → 缓存文件）。 */
        public final Map<String, File> coreJars;

        /** 提交挂载后是否需要预热 Kotlin Coroutines 核心类。 */
        public final boolean warmupCoroutines;

        /** 本次实际执行字节码重定位的底座依赖数量（命中磁盘缓存的不计入）。 */
        public final int depRelocatedCount;

        /** 本次实际执行字节码重定位的框架模块数量（命中磁盘缓存的不计入）。 */
        public final int coreRelocatedCount;

        /**
         * 构造待挂载产物清单。
         *
         * @param depJars            底座依赖缓存文件表
         * @param coreJars           框架核模块缓存文件表
         * @param warmupCoroutines   是否预热协程
         * @param depRelocatedCount  本次重定位的底座依赖数
         * @param coreRelocatedCount 本次重定位的框架模块数
         */
        Prepared(Map<String, File> depJars, Map<String, File> coreJars, boolean warmupCoroutines, int depRelocatedCount, int coreRelocatedCount) {
            this.depJars = Collections.unmodifiableMap(depJars);
            this.coreJars = Collections.unmodifiableMap(coreJars);
            this.warmupCoroutines = warmupCoroutines;
            this.depRelocatedCount = depRelocatedCount;
            this.coreRelocatedCount = coreRelocatedCount;
        }
    }

    /**
     * 根据插件清单与目录合并清单备齐所需的底座依赖与框架模块重定位磁盘缓存（纯磁盘准备，不修改宿主类加载器）。
     * 若所有模块已挂载且底座已就绪，则走零 I/O 快路径直接返回空结果。
     *
     * @param manifest 当前插件清单
     * @param merged   目录预扫合并清单（可为 {@code null}）
     * @param session  已仲裁版本的运行时会话
     * @param config   仓库与缓存配置
     * @return 就绪的待挂载产物清单
     * @throws IOException 下载或重定位失败时抛出
     */
    public static Prepared prepare(PluginManifest manifest, PluginManifest.MergedManifest merged, RuntimeLayers.Session session, Config config) throws IOException {
        String kotlinVersion = (merged != null && merged.kotlinVersion != null) ? merged.kotlinVersion : manifest.kotlinVersion;
        String coroutinesVersion = (merged != null && merged.coroutinesVersion != null) ? merged.coroutinesVersion : manifest.coroutinesVersion;

        String taboolibVer = session.resolvedVersion();
        boolean forceRedownload = config.devMode && config.forceDownloadInDev;

        Set<String> requested = new LinkedHashSet<>(CORE_MODULES);
        if (merged != null && !merged.isEmpty()) {
            requested.addAll(merged.modules);
        }
        if (manifest != null) {
            requested.addAll(manifest.modules);
        }
        if (requested.contains("platform-bukkit")) {
            requested.add("platform-bukkit-xseries");
        }

        // 0. 温启动快路径：所需全部模块已挂载至共享 CoreLayer 且底座依赖就绪时，0 线程 0 磁盘扫描直接返回
        if (!forceRedownload && allModulesMounted(session.core, requested) && isDepsReady(session.deps, kotlinVersion, coroutinesVersion)) {
            return new Prepared(Collections.emptyMap(), Collections.emptyMap(), false, 0, 0);
        }

        // 1. 并发校验/拉取模块 JAR（含温启动本地 SHA-1 校验，避免 30+ 模块在主线程串行读盘）
        List<String> modules = new ArrayList<>(requested.size());
        for (String m : requested) {
            if (m != null) {
                String trimmed = m.trim();
                if (!trimmed.isEmpty() && (session.core == null || !session.core.hasModule(trimmed))) {
                    modules.add(trimmed);
                }
            }
        }
        Map<String, File> coreRaw = new LinkedHashMap<>(modules.size());
        if (modules.size() > 1 && !taboolibVer.endsWith("-SNAPSHOT")) {
            Map<String, File> resolvedMap = new ConcurrentHashMap<>(modules.size());
            runParallel(modules, "TabooLib-Prefetch", m -> {
                resolvedMap.put(m, resolveArtifact(config.repoTaboolib, GROUP_TABOOLIB, m, taboolibVer, config));
                return 0;
            }, true);
            for (String m : modules) {
                File f = resolvedMap.get(m);
                coreRaw.put(m, f != null ? f : resolveArtifact(config.repoTaboolib, GROUP_TABOOLIB, m, taboolibVer, config));
            }
        } else {
            for (String m : modules) {
                coreRaw.put(m, resolveArtifact(config.repoTaboolib, GROUP_TABOOLIB, m, taboolibVer, config));
            }
        }

        // 2. 底座 4 组依赖（Kotlin / Coroutines / Reflex+Analyser / ASM 9）；其余业务三方库均走 @RuntimeDependency
        Map<String, File> depRaw = isDepsReady(session.deps, kotlinVersion, coroutinesVersion)
                ? Collections.emptyMap()
                : resolveDepArtifacts(kotlinVersion, coroutinesVersion, session.deps, config);

        boolean warmupCoroutines = coroutinesVersion != null && !"null".equalsIgnoreCase(coroutinesVersion);
        return prepareFromRawJars(session, depRaw, coreRaw, warmupCoroutines, config);
    }

    /**
     * 基于已经落盘的原始底座 JAR 与模块 JAR 批量校验并按需并行重定位到磁盘缓存目录。
     * 仅当至少存在一个缓存缺失文件时才按需初始化 {@link BytecodeRelocator}，用毕立即关闭。
     *
     * @param session          当前运行时会话
     * @param depRawJars       原始底座依赖 JAR 映射（构件 ID → 原始文件）
     * @param coreRawJars      原始框架模块 JAR 映射（模块名 → 原始文件）
     * @param warmupCoroutines 是否需要预热协程
     * @param config           模块加载配置
     * @return 磁盘就绪的待挂载产物清单
     * @throws IOException 计算摘要或重定位失败时抛出
     */
    public static Prepared prepareFromRawJars(RuntimeLayers.Session session, Map<String, File> depRawJars, Map<String, File> coreRawJars, boolean warmupCoroutines, Config config) throws IOException {
        PluginManifest manifest = session.manifest;
        String resolvedVer = session.resolvedVersion();
        boolean forceReloc = config.devMode && config.forceDownloadInDev;

        BytecodeRelocator[] relocatorHolder = new BytecodeRelocator[1];
        try {
            // 1. 准备共享底座依赖池缓存 JAR
            Map<String, File> depReady = new LinkedHashMap<>();
            int depRelocated = prepareSharedBatch(depRawJars, session.deps::hasArtifact, raw -> depCacheFile(config.cacheDir, raw.getName(), computeSourceDigest(raw)), depReady, forceReloc, "TabooLib-DepsReloc", () -> BytecodeRelocator.ensure(relocatorHolder, depRawJars, config), BytecodeRelocator::relocateDeps);

            // 2. 准备共享框架核缓存 JAR
            Map<String, File> coreReady = new LinkedHashMap<>();
            int coreRelocated = prepareSharedBatch(coreRawJars, session.core::hasModule, raw -> coreCacheFile(config.cacheDir, manifest.series, resolvedVer, raw.getName(), computeSourceDigest(raw)), coreReady, forceReloc, "TabooLib-CoreReloc", () -> BytecodeRelocator.ensure(relocatorHolder, depRawJars, config), BytecodeRelocator::relocateCore);

            return new Prepared(depReady, coreReady, warmupCoroutines, depRelocated, coreRelocated);
        } finally {
            if (relocatorHolder[0] != null) {
                relocatorHolder[0].close();
            }
        }
    }

    /**
     * 计算底座依赖重定位后的确定性磁盘缓存文件路径（位于 {@code <cacheDir>/deps/}）。
     *
     * @param cacheDir     重定位缓存根目录
     * @param rawFileName  原始 JAR 文件名
     * @param sourceDigest 原始 JAR 内容摘要
     * @return 重定位缓存文件目标路径
     */
    public static File depCacheFile(File cacheDir, String rawFileName, String sourceDigest) {
        String hash = shortHash(rawFileName + "|" + sourceDigest + "|" + DEPS_CACHE_SALT + "|" + DEPS_PACKAGE);
        return new File(new File(cacheDir, "deps"), stripExtension(rawFileName) + "-" + hash + ".jar");
    }

    /**
     * 计算框架核模块重定位后的确定性磁盘缓存文件路径（位于 {@code <cacheDir>/core/<series>/}）。
     *
     * @param cacheDir     重定位缓存根目录
     * @param series       共享核系列标识
     * @param resolvedVer  仲裁后的 TabooLib 版本号
     * @param rawFileName  原始模块 JAR 文件名
     * @param sourceDigest 原始 JAR 内容摘要
     * @return 重定位缓存文件目标路径
     */
    public static File coreCacheFile(File cacheDir, String series, String resolvedVer, String rawFileName, String sourceDigest) {
        String safeSeries = series.replaceAll("[^a-zA-Z0-9._-]", "_");
        String hash = shortHash(rawFileName + "|" + sourceDigest + "|" + CORE_CACHE_SALT + "|" + DEPS_PACKAGE + "|" + resolvedVer);
        return new File(new File(cacheDir, "core/" + safeSeries), stripExtension(rawFileName) + "-" + hash + ".jar");
    }

    /**
     * 获取或复用绑定到指定本地库目录与远程仓库 URL 的 {@link MavenRepository} 客户端。
     *
     * @param libraryDir 本地 Maven 缓存目录
     * @param repo       远程仓库 URL
     * @return 缓存的仓库客户端实例
     */
    public static MavenRepository client(File libraryDir, String repo) {
        String key = libraryDir.getAbsolutePath() + "|" + repo;
        return CLIENTS.computeIfAbsent(key, k -> new MavenRepository(libraryDir, Collections.singletonList(repo), Environment.downloadReadTimeoutMs()));
    }

    /**
     * 拉取单个 Maven 构件到本地库目录；在开发模式且开启 {@code forceDownloadInDev} 时会先清理旧的 TabooLib 本地缓存再强制重拉。
     *
     * @param repo     目标仓库 URL
     * @param group    组织 ID
     * @param artifact 构件名
     * @param version  版本号
     * @param config   模块加载配置
     * @return 落盘后的构件文件
     * @throws IOException 下载或校验失败时抛出
     */
    public static File resolveArtifact(String repo, String group, String artifact, String version, Config config) throws IOException {
        Artifact coord = new Artifact(group, artifact, version);
        if (config.devMode && config.forceDownloadInDev && GROUP_TABOOLIB.equals(group)) {
            File local = new File(config.libraryDir, coord.path());
            if (local.isFile()) local.delete();
            File sha = new File(local.getPath() + ".sha1");
            if (sha.isFile()) sha.delete();
            return new MavenRepository(config.libraryDir, Collections.singletonList(repo), Environment.downloadReadTimeoutMs()).fetch(coord);
        }
        return client(config.libraryDir, repo).fetch(coord);
    }

    /**
     * 提取 Multi-Release JAR 版本目录前缀（如 {@code META-INF/versions/17/}），非 MR 条目返回空串。
     *
     * @param entryName JAR 条目路径名
     * @return 版本前缀（含末尾斜杠）或空串
     */
    public static String extractMultiReleasePrefix(String entryName) {
        if (entryName == null || !entryName.startsWith("META-INF/versions/")) {
            return "";
        }
        int start = "META-INF/versions/".length();
        int slash = entryName.indexOf('/', start);
        if (slash <= start) {
            return "";
        }
        for (int i = start; i < slash; i++) {
            char c = entryName.charAt(i);
            if (c < '0' || c > '9') {
                return "";
            }
        }
        return entryName.substring(0, slash + 1);
    }

    /**
     * 计算原始 JAR 的稳定内容摘要：优先读取伴生 {@code .sha1} 文件，缺失时计算文件 SHA-1 并按文件元数据戳缓存。
     *
     * @param raw 原始 JAR 文件
     * @return 十六进制摘要字符串
     * @throws IOException 读取文件失败时抛出
     */
    static String computeSourceDigest(File raw) throws IOException {
        File shaSidecar = new File(raw.getPath() + ".sha1");
        String shaStamp = fileStamp(shaSidecar);
        if (shaStamp != null) {
            String key = "sha:" + shaSidecar.getAbsolutePath() + "|" + shaStamp;
            String hit = SOURCE_DIGESTS.get(key);
            if (hit != null) return hit;
            String val = new String(Files.readAllBytes(shaSidecar.toPath()), StandardCharsets.UTF_8).trim();
            SOURCE_DIGESTS.put(key, val);
            return val;
        }
        String key = "raw:" + raw.getAbsolutePath() + "|" + fileStamp(raw);
        String hit = SOURCE_DIGESTS.get(key);
        if (hit != null) return hit;
        String val = Artifact.sha1(raw);
        SOURCE_DIGESTS.put(key, val);
        return val;
    }

    /**
     * 按底座依赖数组 {@code {group, artifact, version, repoKey}} 路由至对应仓库并拉取构件文件。
     *
     * @param dep    底座依赖坐标数组
     * @param config 模块加载配置
     * @return 落盘后的构件文件
     * @throws IOException 下载或校验失败时抛出
     */
    static File resolveDepArtifact(String[] dep, Config config) throws IOException {
        String repo = "taboolib".equals(dep[3]) ? config.repoTaboolib : config.repoCentral;
        return resolveArtifact(repo, dep[0], dep[1], dep[2], config);
    }

    /**
     * 校验文件是否为非空常规文件；对于 {@code .jar} / {@code .zip} 额外确认可正常打开且至少包含一个条目。
     *
     * @param file 待校验文件
     * @return 完整有效时返回 {@code true}
     */
    static boolean isValidNonEmptyFile(File file) {
        if (file == null) return false;
        try {
            BasicFileAttributes attrs = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
            if (!attrs.isRegularFile() || attrs.size() <= 0) {
                return false;
            }
            if (file.getName().endsWith(".jar") || file.getName().endsWith(".zip")) {
                try (ZipFile zf = new ZipFile(file)) {
                    return zf.size() > 0;
                }
            }
            return true;
        } catch (IOException ex) {
            return false;
        }
    }

    /**
     * 去除文件名的最后一个扩展名段（无点号或点号在首位时原样返回）。
     *
     * @param fileName 原文件名
     * @return 去掉扩展名后的基名
     */
    static String stripExtension(String fileName) {
        int idx = fileName.lastIndexOf('.');
        return idx > 0 ? fileName.substring(0, idx) : fileName;
    }

    /**
     * 清空仓库客户端缓存与源文件摘要缓存（仅供测试环境重置）。
     */
    static void clearCaches() {
        CLIENTS.clear();
        SOURCE_DIGESTS.clear();
    }

    /**
     * 对一批原始 JAR 执行缓存路径映射与差异筛选：跳过已挂载项，对缺失或强制重建的项并发执行重定位。
     *
     * @param rawJars           原始 JAR 映射
     * @param alreadyMounted    判断是否已挂载至目标池的谓词
     * @param cachePath         计算目标缓存文件路径的函数
     * @param readyOut          输出就绪缓存文件表（所有未挂载项均写入此表）
     * @param forceReloc        是否无视现有缓存强制重定位
     * @param threadName        并发重定位工作线程名
     * @param relocatorSupplier 延迟初始化 {@link BytecodeRelocator} 的提供器
     * @param relocateOp        实际单文件重定位操作
     * @return 本次实际执行重定位的 JAR 数量
     * @throws IOException 计算摘要、初始化重定位器或改写 JAR 失败时抛出
     */
    private static int prepareSharedBatch(Map<String, File> rawJars, Predicate<String> alreadyMounted, CachePathResolver cachePath, Map<String, File> readyOut, boolean forceReloc, String threadName, RelocatorSupplier relocatorSupplier, SharedRelocateOp relocateOp) throws IOException {
        if (rawJars == null || rawJars.isEmpty()) return 0;
        List<Map.Entry<String, File>> pending = new ArrayList<>(rawJars.size());
        for (Map.Entry<String, File> entry : rawJars.entrySet()) {
            if (!alreadyMounted.test(entry.getKey())) {
                pending.add(entry);
            }
        }
        if (pending.isEmpty()) return 0;
        List<File[]> missing = Collections.synchronizedList(new ArrayList<>());
        if (pending.size() > 2) {
            Map<String, File> resolved = new ConcurrentHashMap<>(pending.size());
            runParallel(pending, threadName + "-Check", entry -> {
                File raw = entry.getValue();
                File cached = cachePath.resolve(raw);
                resolved.put(entry.getKey(), cached);
                if (forceReloc || !isValidNonEmptyFile(cached)) {
                    missing.add(new File[]{raw, cached});
                }
                return 0;
            }, false);
            for (Map.Entry<String, File> entry : pending) {
                readyOut.put(entry.getKey(), resolved.get(entry.getKey()));
            }
        } else {
            for (Map.Entry<String, File> entry : pending) {
                File raw = entry.getValue();
                File cached = cachePath.resolve(raw);
                readyOut.put(entry.getKey(), cached);
                if (forceReloc || !isValidNonEmptyFile(cached)) {
                    missing.add(new File[]{raw, cached});
                }
            }
        }
        if (missing.isEmpty()) return 0;
        BytecodeRelocator relocator = relocatorSupplier.get();
        return relocateMissing(missing, forceReloc, threadName, (raw, out) -> relocateOp.run(relocator, raw, out, DEPS_RELOCATION_MAP));
    }

    /**
     * 对缺失缓存的 {@code [raw, out]} 文件对加目标文件路径锁并发执行重定位，避免并发重复写入同一缓存文件。
     *
     * @param missing    待重定位的 {@code [raw, out]} 列表
     * @param forceReloc 是否强制重建
     * @param threadName 工作线程名
     * @param op         单文件重定位回调
     * @return 实际重定位完成的文件数量
     * @throws IOException 任意任务失败或被中断时抛出
     */
    private static int relocateMissing(List<File[]> missing, boolean forceReloc, String threadName, RelocateOp op) throws IOException {
        return runParallel(missing, threadName, pair -> {
            synchronized (RuntimeLayers.lock("file:" + pair[1].getAbsolutePath())) {
                if (forceReloc || !isValidNonEmptyFile(pair[1])) {
                    op.run(pair[0], pair[1]);
                    return 1;
                }
                return 0;
            }
        }, false);
    }

    /**
     * 解析当前会话缺失的底座依赖（Kotlin 标准库、可选 Coroutines 及 {@link #BOOTSTRAP_DEPS}）原始 JAR。
     *
     * @param kotlinVersion     协商后的 Kotlin 版本（{@code null} 或 {@code "null"} 时跳过 Kotlin/Coroutines）
     * @param coroutinesVersion 协商后的 Coroutines 版本
     * @param deps              当前底座依赖层视图（用于跳过已挂载构件）
     * @param config            模块加载配置
     * @return 缺失底座构件的 {@code id → rawFile} 映射
     * @throws IOException 下载构件失败时抛出
     */
    private static Map<String, File> resolveDepArtifacts(String kotlinVersion, String coroutinesVersion, RuntimeLayers.DepsLayer deps, Config config) throws IOException {
        List<String[]> specs = new ArrayList<>();
        if (kotlinVersion != null && !"null".equalsIgnoreCase(kotlinVersion)) {
            if (deps == null || !deps.hasArtifact("kotlin-stdlib")) {
                specs.add(new String[]{"kotlin-stdlib", config.repoCentral, GROUP_KOTLIN, "kotlin-stdlib", kotlinVersion});
            }
            if (deps == null || !deps.hasArtifact("kotlin-stdlib-jdk8")) {
                specs.add(new String[]{"kotlin-stdlib-jdk8", config.repoCentral, GROUP_KOTLIN, "kotlin-stdlib-jdk8", kotlinVersion});
            }
            if (deps == null || !deps.hasArtifact("kotlin-reflect")) {
                specs.add(new String[]{"kotlin-reflect", config.repoCentral, GROUP_KOTLIN, "kotlin-reflect", kotlinVersion});
            }
            if (coroutinesVersion != null && !"null".equalsIgnoreCase(coroutinesVersion) && (deps == null || !deps.hasArtifact("kotlinx-coroutines-core-jvm"))) {
                specs.add(new String[]{"kotlinx-coroutines-core-jvm", config.repoCentral, GROUP_KOTLINX, "kotlinx-coroutines-core-jvm", coroutinesVersion});
            }
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String[] dep : BOOTSTRAP_DEPS) {
            String id = dep[0] + ":" + dep[1];
            if ((deps != null && deps.hasArtifact(id)) || !seen.add(id)) continue;
            String repo = "taboolib".equals(dep[3]) ? config.repoTaboolib : config.repoCentral;
            specs.add(new String[]{id, repo, dep[0], dep[1], dep[2]});
        }
        Map<String, File> raw = new LinkedHashMap<>(specs.size());
        if (specs.size() > 1) {
            Map<String, File> resolved = new ConcurrentHashMap<>(specs.size());
            runParallel(specs, "TabooLib-DepsPrefetch", spec -> {
                resolved.put(spec[0], resolveArtifact(spec[1], spec[2], spec[3], spec[4], config));
                return 0;
            }, false);
            for (String[] spec : specs) {
                raw.put(spec[0], resolved.get(spec[0]));
            }
        } else {
            for (String[] spec : specs) {
                raw.put(spec[0], resolveArtifact(spec[1], spec[2], spec[3], spec[4], config));
            }
        }
        return raw;
    }

    /**
     * 检查目标集合中的所有非空模块是否均已挂载到指定 {@link RuntimeLayers.CoreLayer}。
     *
     * @param core    框架核层视图
     * @param modules 待检查模块集合
     * @return 全部已挂载时返回 {@code true}
     */
    private static boolean allModulesMounted(RuntimeLayers.CoreLayer core, Set<String> modules) {
        if (core == null) return false;
        for (String m : modules) {
            if (m != null && !m.trim().isEmpty() && !core.hasModule(m.trim())) return false;
        }
        return true;
    }

    /**
     * 检查共享底座依赖层是否已具备所需的 Kotlin、Coroutines（含预热）及全部 {@link #BOOTSTRAP_DEPS} 构件。
     *
     * @param deps              底座依赖层视图
     * @param kotlinVersion     所需 Kotlin 版本
     * @param coroutinesVersion 所需 Coroutines 版本
     * @return 全部就绪时返回 {@code true}
     */
    private static boolean isDepsReady(RuntimeLayers.DepsLayer deps, String kotlinVersion, String coroutinesVersion) {
        if (deps == null) return false;
        if (kotlinVersion != null && !"null".equalsIgnoreCase(kotlinVersion)) {
            if (!deps.hasArtifact("kotlin-stdlib") || !deps.hasArtifact("kotlin-stdlib-jdk8") || !deps.hasArtifact("kotlin-reflect")) return false;
            if (coroutinesVersion != null && !"null".equalsIgnoreCase(coroutinesVersion) && (!deps.hasArtifact("kotlinx-coroutines-core-jvm") || !deps.isCoroutinesWarmupScheduled())) {
                return false;
            }
        }
        for (String[] dep : BOOTSTRAP_DEPS) {
            if (!deps.hasArtifact(dep[0] + ":" + dep[1])) return false;
        }
        return true;
    }

    /**
     * 读取常规文件的 {@code size:lastModifiedMillis} 轻量快照戳，文件不存在或不可读时返回 {@code null}。
     *
     * @param file 目标文件
     * @return 文件戳字符串或 {@code null}
     */
    private static String fileStamp(File file) {
        if (file == null) return null;
        try {
            BasicFileAttributes attrs = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
            return attrs.isRegularFile() ? attrs.size() + ":" + attrs.lastModifiedTime().toMillis() : null;
        } catch (IOException ex) {
            return null;
        }
    }

    /**
     * 计算 UTF-8 字符串的 8 位 SHA-1 十六进制短哈希（用于缓存文件名去冲突）。
     *
     * @param data 原始指纹文本
     * @return 8 位小写十六进制哈希
     */
    private static String shortHash(String data) {
        return Artifact.sha1(data.getBytes(StandardCharsets.UTF_8)).substring(0, 8);
    }

    /**
     * 使用临时守护线程池并发执行一批 I/O 任务并汇总返回值；单项时直接在当前线程执行。
     *
     * @param <T>          任务输入元素类型
     * @param items        待处理元素列表
     * @param threadName   工作线程名称
     * @param action       单元素执行逻辑
     * @param ignoreErrors 为 {@code true} 时忽略单项失败（用于预取）
     * @return 所有成功任务返回值之和
     * @throws IOException {@code ignoreErrors} 为 {@code false} 且任一任务抛出异常或被中断时抛出
     */
    private static <T> int runParallel(List<T> items, String threadName, IOFunction<T> action, boolean ignoreErrors) throws IOException {
        if (items.size() == 1) {
            return action.apply(items.get(0));
        }
        int threads = Math.min(items.size(), Math.min(8, Math.max(2, Runtime.getRuntime().availableProcessors())));
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<Integer>> futures = new ArrayList<>(items.size());
            for (T item : items) {
                futures.add(pool.submit(() -> action.apply(item)));
            }
            int sum = 0;
            for (Future<Integer> f : futures) {
                try {
                    sum += f.get();
                } catch (ExecutionException ee) {
                    if (ignoreErrors) continue;
                    Throwable cause = ee.getCause();
                    if (cause instanceof IOException) throw (IOException) cause;
                    if (cause instanceof RuntimeException) throw (RuntimeException) cause;
                    if (cause instanceof Error) throw (Error) cause;
                    throw new IOException(threadName + " failed", cause);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    if (!ignoreErrors) throw new IOException("Interrupted during " + threadName, ie);
                    break;
                }
            }
            return sum;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 根据原始 JAR 计算其重定位后磁盘缓存路径的函数接口。 */
    @FunctionalInterface
    private interface CachePathResolver {
        /**
         * 计算给定原始 JAR 对应的缓存文件路径。
         *
         * @param raw 原始 JAR 文件
         * @return 缓存目标文件
         * @throws IOException 计算源文件摘要失败时抛出
         */
        File resolve(File raw) throws IOException;
    }

    /** 延迟获取 {@link BytecodeRelocator} 实例的供应接口。 */
    @FunctionalInterface
    private interface RelocatorSupplier {
        /**
         * 获取或初始化字节码重定位器。
         *
         * @return 重定位器实例
         * @throws IOException 初始化 ASM 9 环境失败时抛出
         */
        BytecodeRelocator get() throws IOException;
    }

    /** 单文件字节码重定位执行回调。 */
    @FunctionalInterface
    private interface RelocateOp {
        /**
         * 将 {@code raw} 重定位写入 {@code out}。
         *
         * @param raw 原始 JAR 文件
         * @param out 目标缓存 JAR 文件
         * @throws IOException 重定位失败时抛出
         */
        void run(File raw, File out) throws IOException;
    }

    /** 使用指定重定位器与固定映射表执行单文件重定位的操作接口。 */
    @FunctionalInterface
    private interface SharedRelocateOp {
        /**
         * 执行共享池重定位操作。
         *
         * @param relocator 字节码重定位器
         * @param raw       原始 JAR 文件
         * @param out       目标缓存 JAR 文件
         * @param map       斜杠包前缀重定位表
         * @throws IOException 重定位失败时抛出
         */
        void run(BytecodeRelocator relocator, File raw, File out, Map<String, String> map) throws IOException;
    }

    /**
     * 可抛出 {@link IOException} 并返回整数计数的任务函数接口。
     *
     * @param <T> 任务输入元素类型
     */
    @FunctionalInterface
    private interface IOFunction<T> {
        /**
         * 处理单个输入元素并返回计数。
         *
         * @param item 输入元素
         * @return 执行结果计数
         * @throws IOException 处理失败时抛出
         */
        int apply(T item) throws IOException;
    }
}

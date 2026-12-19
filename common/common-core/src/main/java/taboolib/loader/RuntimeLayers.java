package taboolib.loader;

import taboolib.boot.ClassLoaderBridge;
import taboolib.boot.ClassLoaderRegistry;
import taboolib.boot.ClassLoaderRouter;
import taboolib.boot.PluginManifest;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * 全服共享运行时层管理器（{@link DepsLayer} 共享底座依赖层 + {@link CoreLayer} 共享框架核层）、
 * 防分裂门禁、一次性路由挂载与插件卸载租约。
 */
public final class RuntimeLayers {

    /** 全服共享底座依赖层 ID。 */
    private static final String DEPS_LAYER_ID = "taboolib:deps";

    /** 共享装配器层（{@code :common:common-core}）的注册 ID 前缀。 */
    private static final String LOADER_LAYER_PREFIX = "taboolib:loader:";

    /** 共享框架核层（{@code taboolib.*}）的注册 ID 前缀。 */
    private static final String CORE_LAYER_PREFIX = "taboolib:core:";

    /** 跨加载器共享互斥锁命名空间（位于 {@link ClassLoaderBridge#sharedMap(String)} 下）。 */
    private static final String NS_LOCKS = "locks";

    /** 跨加载器共享的重定位三方依赖包前缀命名空间（位于 {@link ClassLoaderBridge#sharedMap(String)} 下）。 */
    private static final String NS_CORE_RELOCATED = "core-relocated-prefixes";

    /** 按共享核注册 ID 隔离的运行期挂载依赖精确包名表前缀（位于 {@link ClassLoaderBridge#sharedMap(String)} 下）。 */
    private static final String NS_CORE_PACKAGES_PREFIX = "core-dep-packages:";

    /** 保护全局 {@link #depsLayer} 单例视图读写的互斥锁。 */
    private static final Object DEPS_LOCK = new Object();

    /** 按共享核 {@code series} 索引的当前存活 {@link CoreLayer} 视图映射。 */
    private static final ConcurrentHashMap<String, CoreLayer> CORE_LAYERS = new ConcurrentHashMap<>();

    /** 当前存活的全局共享底座依赖层视图（无持有者时清空为 {@code null}）。 */
    private static DepsLayer depsLayer;

    /** 工具类禁止实例化。 */
    private RuntimeLayers() {
    }

    /**
     * 校验门禁、仲裁目标版本并申请 {@code DepsLayer}/{@code CoreLayer} 租约；此阶段不修改宿主 {@code ClassLoader}，
     * 待 {@link ModuleLoader} 备齐全部磁盘 JAR 后再由 {@link Session#commit} 一次性挂载。
     *
     * @param manifest     当前插件清单
     * @param merged       目录预扫合并清单（可为 {@code null}）
     * @param serverParent 服务端共享父加载器
     * @return 持有共享层租约的挂载前会话
     * @throws IllegalArgumentException 插件清单未声明共享运行时模式时抛出
     * @throws IllegalStateException    运行期热装要求高于已挂载共享核版本时抛出（拒绝同包脑裂）
     */
    public static Session openSession(PluginManifest manifest, PluginManifest.MergedManifest merged, ClassLoader serverParent) {
        return openSession(manifest, merged, serverParent, null);
    }

    /**
     * 开启挂载前会话，允许通过环境属性 {@code core-version} 显式锁定共享核版本（用于兼容未包含新仲裁逻辑的旧插件）。
     */
    public static Session openSession(PluginManifest manifest, PluginManifest.MergedManifest merged, ClassLoader serverParent, Properties env) {
        if (!manifest.isSharedMode()) {
            throw new IllegalArgumentException("Manifest is not in shared runtime mode: " + manifest.pluginId);
        }
        String coreOverride = env != null ? env.getProperty("core-version") : null;
        if (coreOverride != null) {
            coreOverride = coreOverride.trim();
            if (coreOverride.isEmpty()) coreOverride = null;
        }
        DepsLayer deps = acquireDeps(serverParent, manifest.pluginId);
        CoreLayer core;
        synchronized (lock("runtime-attach:" + manifest.series)) {
            String targetVer = manifest.version;
            int targetBuild = manifest.build;
            CoreLayer mounted = CORE_LAYERS.get(manifest.series);
            if (mounted != null && mounted.activePluginCount() > 0) {
                targetVer = mounted.version;
                targetBuild = mounted.build;
            } else if (coreOverride != null) {
                targetVer = coreOverride;
                targetBuild = 0;
                System.out.println("[TabooLib] Core version pinned via core-version override: " + coreOverride + " (series " + manifest.series + ")");
            } else if (merged != null && !merged.isEmpty() && PluginManifest.compareVersion(merged.version, merged.build, targetVer, targetBuild) >= 0) {
                targetVer = merged.version;
                targetBuild = merged.build;
            }
            core = acquireCore(manifest.series, targetVer, targetBuild, deps, manifest.pluginId);
            // 仅对 CoreLayer（TabooLib 版本）做防分裂门禁；不对 DepsLayer 已挂载的 Kotlin / Coroutines 版本做热装校验。
            // 已知且不会处理：正常开机同服由 Pre-scan 统一取最高 Kotlin / Coroutines 版本；若开机已锁定低版本 Kotlin 后运行期热装更高版本 Kotlin 插件，可能因缺少高版本 stdlib API 而失败，需重启生效。
            if (coreOverride == null && PluginManifest.compareVersion(manifest.version, manifest.build, core.version, core.build) > 0) {
                releaseCore(core);
                releaseDeps(deps);
                throw new IllegalStateException("REFUSE_SPLIT_RUNTIME: plugin '" + manifest.pluginId + "' requires " + manifest.version + " > mounted " + core.version + " for series " + manifest.series + ". Refusing split-brain private RuntimeCL under shared package '" + ModuleLoader.ROOT_PACKAGE + "'; restart server to merge via Pre-scan.");
            }
            if (coreOverride == null && !manifest.version.equals(core.version) && manifest.build == 0 && core.build == 0) {
                System.err.println("[TabooLib] WARNING: plugin '" + manifest.pluginId + "' declares " + manifest.version + " (no build id) but mounted core is " + core.version + " (no build id); hash versions cannot be ordered reliably.");
            }
        }
        return new Session(manifest, deps, core);
    }

    /**
     * 生成 {@code :common:common-core} 装配器共享层的注册 ID（格式：{@code taboolib:loader:<series>}）。
     *
     * @param series 共享核大代系列标识（如 {@code 6.5}）
     * @return 归一化后的 loader 层注册 ID
     */
    public static String loaderId(String series) {
        return LOADER_LAYER_PREFIX + normalizeSegment(series);
    }

    /**
     * 生成共享框架核层的注册 ID（格式：{@code taboolib:core:<series>}）。
     *
     * @param series 共享核大代系列标识（如 {@code 6.5}）
     * @return 归一化后的框架核层注册 ID
     */
    public static String coreId(String series) {
        return CORE_LAYER_PREFIX + normalizeSegment(series);
    }

    /**
     * 按存活框架核共享加载器反查同 {@code series} 对应的 loader 层注册 ID；{@code coreLoader} 不是任何存活框架核层时返回 {@code null}。
     *
     * @param coreLoader 框架核共享类加载器实例
     * @return 对应的 loader 层注册 ID，未匹配时返回 {@code null}
     */
    public static String loaderIdOf(ClassLoader coreLoader) {
        String id = ClassLoaderRegistry.findId(coreLoader);
        if (id == null || !id.startsWith(CORE_LAYER_PREFIX)) {
            return null;
        }
        int sep = id.indexOf(':', CORE_LAYER_PREFIX.length());
        String seriesSeg = sep > 0 ? id.substring(CORE_LAYER_PREFIX.length(), sep) : id.substring(CORE_LAYER_PREFIX.length());
        return LOADER_LAYER_PREFIX + seriesSeg;
    }

    /**
     * 将层 ID 分段规范化为小写字母、数字和下划线。
     *
     * @param raw 原始分段字符串
     * @return 规范化后的分段
     */
    private static String normalizeSegment(String raw) {
        return raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
    }

    /**
     * 按键获取跨类加载器共享的互斥锁对象（用于版本挂载临界区与目标缓存文件写锁）。
     *
     * @param key 锁键名
     * @return 唯一的互斥锁对象
     */
    static Object lock(String key) {
        return ClassLoaderBridge.sharedMap(NS_LOCKS).computeIfAbsent(key, k -> new Object());
    }

    /**
     * 获取或创建全局共享底座依赖层 {@link DepsLayer} 并为 {@code holder} 登记租约。
     *
     * @param serverParent 服务端共享父加载器（包装为 {@link ShieldingParentClassLoader} 防穿透）
     * @param holder       租约持有者标识
     * @return 绑定新租约的 {@link DepsLayer} 视图
     */
    static DepsLayer acquireDeps(ClassLoader serverParent, String holder) {
        ClassLoader shielded = serverParent != null ? new ShieldingParentClassLoader(serverParent) : null;
        ClassLoaderRegistry.Lease lease = ClassLoaderRegistry.acquire(DEPS_LAYER_ID, shielded, holder);
        synchronized (DEPS_LOCK) {
            if (depsLayer != null && depsLayer.classLoader() == lease.loader()) {
                return new DepsLayer(depsLayer, lease);
            }
            depsLayer = new DepsLayer(lease);
            return depsLayer;
        }
    }

    /**
     * 登记已挂载至 {@link CoreLayer} 的重定位三方包前缀（如 {@code org.yaml.snakeyaml_2_6.}），
     * 让 {@code CoreLayer} 加载这些包内的类时直接落入本层，跳过向 {@code DepsLayer} 与服务端父加载器的无效穿透。
     *
     * @param prefix 包前缀（点分或斜杠分隔均可）
     */
    public static void registerCoreRelocatedPrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return;
        }
        String normalized = prefix.replace('/', '.');
        if (!normalized.endsWith(".")) {
            normalized = normalized + ".";
        }
        ClassLoaderBridge.sharedMap(NS_CORE_RELOCATED).put(normalized, Boolean.TRUE);
    }

    /**
     * 扫描并登记已挂载至 {@link CoreLayer} 的运行期依赖 JAR 内的精确包名集合，
     * 使插件侧 {@link ClassLoaderRouter} 能按需委托共享核加载暴露的三方类（如未重定位的 {@code io.lettuce.core.*}
     * 及重定位后的 {@code org.apache.commons.pool2_2_12_1.*}），同时不影响未挂载包（如服务端 Netty）。
     *
     * @param coreLoader 目标共享框架核类加载器
     * @param jarFile    已挂载的最终 JAR 文件
     */
    public static void registerCoreDependencyJar(ClassLoader coreLoader, File jarFile) {
        if (coreLoader == null || jarFile == null || !jarFile.isFile()) {
            return;
        }
        String coreId = ClassLoaderRegistry.findId(coreLoader);
        if (coreId == null || !coreId.startsWith(CORE_LAYER_PREFIX)) {
            return;
        }
        Map<String, Object> packages = ClassLoaderBridge.sharedMap(corePackagesNamespace(coreId));
        try (JarFile jar = new JarFile(jarFile)) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (!name.endsWith(".class")) {
                    continue;
                }
                if (name.startsWith("META-INF/versions/")) {
                    int nextSlash = name.indexOf('/', "META-INF/versions/".length());
                    if (nextSlash < 0) {
                        continue;
                    }
                    name = name.substring(nextSlash + 1);
                }
                if (name.startsWith("META-INF/") || "module-info.class".equals(name)) {
                    continue;
                }
                int lastSlash = name.lastIndexOf('/');
                if (lastSlash <= 0) {
                    continue;
                }
                packages.put(name.substring(0, lastSlash).replace('/', '.'), Boolean.TRUE);
            }
        } catch (IOException ignored) {
        }
    }

    private static String corePackagesNamespace(String coreId) {
        return NS_CORE_PACKAGES_PREFIX + coreId;
    }

    /**
     * 暴露 {@link CoreLayer} 运行期按需挂载依赖（如未重定位的 {@code io.lettuce.core.*} 与重定位三方包）的轻量只读视图；
     * 未命中登记包名时直接以无堆栈 {@link FastClassNotFoundException} 放行回退至插件原始父加载器，
     * 避免劫持服务端同名库或根路径资源。
     */
    private static final class CoreDependencyViewClassLoader extends ClassLoader {
        static {
            ClassLoader.registerAsParallelCapable();
        }

        private final ClassLoader core;
        private final Map<String, Object> packages;
        private final Map<String, Object> relocated;

        CoreDependencyViewClassLoader(ClassLoader core, String coreId) {
            super(null);
            this.core = core;
            this.packages = ClassLoaderBridge.sharedMap(corePackagesNamespace(coreId));
            this.relocated = ClassLoaderBridge.sharedMap(NS_CORE_RELOCATED);
        }

        private boolean matchesPackage(String pkg) {
            if (pkg.isEmpty()) {
                return false;
            }
            if (!packages.isEmpty() && packages.containsKey(pkg)) {
                return true;
            }
            if (!relocated.isEmpty()) {
                String withDot = pkg + ".";
                for (String prefix : relocated.keySet()) {
                    if (withDot.startsWith(prefix)) {
                        return true;
                    }
                }
            }
            return false;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            int dot = name.lastIndexOf('.');
            if (dot > 0 && matchesPackage(name.substring(0, dot))) {
                return core.loadClass(name);
            }
            throw new FastClassNotFoundException(name);
        }

        @Override
        public URL getResource(String name) {
            if (name != null) {
                int slash = name.lastIndexOf('/');
                if (slash > 0 && matchesPackage(name.substring(0, slash).replace('/', '.'))) {
                    return core.getResource(name);
                }
            }
            return null;
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (name != null) {
                int slash = name.lastIndexOf('/');
                if (slash > 0 && matchesPackage(name.substring(0, slash).replace('/', '.'))) {
                    return core.getResources(name);
                }
            }
            return Collections.emptyEnumeration();
        }
    }

    private static boolean isCoreRelocatedClass(String name) {
        Map<String, Object> prefixes = ClassLoaderBridge.sharedMap(NS_CORE_RELOCATED);
        if (prefixes.isEmpty()) {
            return false;
        }
        for (String prefix : prefixes.keySet()) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 获取或创建指定系列的共享框架核层 {@link CoreLayer} 并为 {@code holder} 登记租约。
     *
     * @param series  共享核系列标识
     * @param version 仲裁确定的 TabooLib 版本号
     * @param build   仲裁确定的构建号
     * @param deps    底座依赖层（其类加载器作为框架核层的 parent）
     * @param holder  租约持有者标识
     * @return 绑定新租约的 {@link CoreLayer} 视图
     */
    static CoreLayer acquireCore(String series, String version, int build, DepsLayer deps, String holder) {
        ClassLoader coreParent = new CoreParentClassLoader(deps.classLoader());
        ClassLoaderRegistry.Lease lease = ClassLoaderRegistry.acquire(coreId(series), coreParent, holder);
        synchronized (CORE_LAYERS) {
            CoreLayer existing = CORE_LAYERS.get(series);
            if (existing != null && existing.classLoader() == lease.loader()) {
                return new CoreLayer(existing, lease, deps);
            }
            CoreLayer created = new CoreLayer(series, version, build, lease, deps);
            CORE_LAYERS.put(series, created);
            return created;
        }
    }

    /**
     * 释放 {@link CoreLayer} 租约；当最后一个持有者退出时从 {@link #CORE_LAYERS} 中摘除缓存视图。
     *
     * @param core 待释放的框架核层视图
     */
    private static void releaseCore(CoreLayer core) {
        closeQuietly(core.shared);
        if (core.shared.holderCount() == 0) {
            synchronized (CORE_LAYERS) {
                CoreLayer existing = CORE_LAYERS.get(core.series);
                if (existing != null && existing.classLoader() == core.classLoader()) {
                    CORE_LAYERS.remove(core.series);
                    ClassLoaderBridge.sharedMap(corePackagesNamespace(core.shared.id())).clear();
                    if (CORE_LAYERS.isEmpty()) {
                        ClassLoaderBridge.sharedMap(NS_CORE_RELOCATED).clear();
                    }
                }
            }
        }
    }

    /**
     * 释放 {@link DepsLayer} 租约；当最后一个持有者退出时清空全局 {@link #depsLayer} 引用。
     *
     * @param deps 待释放的底座依赖层视图
     */
    private static void releaseDeps(DepsLayer deps) {
        closeQuietly(deps.shared);
        if (deps.shared.holderCount() == 0) {
            synchronized (DEPS_LOCK) {
                if (depsLayer != null && depsLayer.classLoader() == deps.classLoader()) {
                    depsLayer = null;
                }
            }
        }
    }

    /**
     * 查找当前存活且至少有一个活跃持有者的指定系列 {@link CoreLayer}。
     *
     * @param series 共享核系列标识
     * @return 存活的框架核层视图，不存在或无持有者时返回 {@code null}
     */
    static CoreLayer findActiveCore(String series) {
        if (series == null) {
            return null;
        }
        CoreLayer core = CORE_LAYERS.get(series);
        return (core != null && core.activePluginCount() > 0) ? core : null;
    }

    /**
     * 返回当前存活的全局 {@link DepsLayer} 视图（不存在时为 {@code null}）。
     *
     * @return 存活的底座依赖层视图或 {@code null}
     */
    static DepsLayer findActiveDeps() {
        synchronized (DEPS_LOCK) {
            return depsLayer;
        }
    }

    /**
     * 清空内存中的共享层视图缓存与共享锁表（仅供测试环境重置）。
     */
    static void clearState() {
        for (CoreLayer layer : CORE_LAYERS.values()) {
            ClassLoaderBridge.sharedMap(corePackagesNamespace(layer.shared.id())).clear();
        }
        CORE_LAYERS.clear();
        ClassLoaderBridge.sharedMap(NS_CORE_RELOCATED).clear();
        synchronized (DEPS_LOCK) {
            depsLayer = null;
        }
        ClassLoaderBridge.sharedMap(NS_LOCKS).clear();
    }

    /**
     * 静默关闭可关闭资源，忽略任何异常。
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

    /**
     * 挂载前会话：持有已仲裁的 {@code DepsLayer}/{@code CoreLayer} 租约，完成后通过 {@link #commit} 一次性挂接路由。
     */
    public static final class Session {

        /** 触发本次会话的插件清单。 */
        public final PluginManifest manifest;

        /** 本次会话持有的底座依赖层视图。 */
        public final DepsLayer deps;

        /** 本次会话持有的框架核层视图。 */
        public final CoreLayer core;

        /** 会话终结标记（确保 {@link #commit} 与 {@link #abort} 互斥且至多执行一次）。 */
        private final AtomicBoolean finalized = new AtomicBoolean(false);

        /**
         * 构造挂载前会话。
         *
         * @param manifest 插件清单
         * @param deps     底座依赖层视图
         * @param core     框架核层视图
         */
        Session(PluginManifest manifest, DepsLayer deps, CoreLayer core) {
            this.manifest = manifest;
            this.deps = deps;
            this.core = core;
        }

        /**
         * 返回本次会话仲裁锁定的目标 TabooLib 版本号。
         *
         * @return 共享核版本号
         */
        public String resolvedVersion() {
            return core.version;
        }

        /**
         * 将已备齐的底座与框架核缓存 JAR 挂载进共享层、按需预热协程类，并一次性将路由嫁接到插件类加载器。
         * 过程中任意步骤失败均自动回滚路由并释放共享层租约。
         *
         * @param prepared          由 {@link ModuleLoader#prepare} 产出的磁盘就绪缓存清单
         * @param pluginClassLoader 目标插件类加载器
         * @return 运行期卸载租约句柄
         * @throws IOException           URL 转换或挂载失败时抛出
         * @throws IllegalStateException 会话已被提交或中止时抛出
         */
        public Lease commit(ModuleLoader.Prepared prepared, ClassLoader pluginClassLoader) throws IOException {
            if (!finalized.compareAndSet(false, true)) {
                throw new IllegalStateException("Session already finalized for " + manifest.pluginId);
            }
            ClassLoaderRouter.Handle router = null;
            try {
                boolean scheduleCoroutinesWarmup = false;
                synchronized (deps.classLoader()) {
                    for (Map.Entry<String, File> e : prepared.depJars.entrySet()) {
                        deps.attachArtifact(e.getKey(), e.getValue().toURI().toURL());
                    }
                    if (prepared.warmupCoroutines && !deps.isCoroutinesWarmed() && !deps.isCoroutinesWarmupScheduled()) {
                        scheduleCoroutinesWarmup = true;
                    }
                }
                synchronized (core.classLoader()) {
                    for (Map.Entry<String, File> e : prepared.coreJars.entrySet()) {
                        core.attachModule(e.getKey(), e.getValue().toURI().toURL());
                    }
                }
                List<ClassLoaderRouter.Route> routes = new ArrayList<>(3);
                routes.add(ClassLoaderRouter.Route.of(ModuleLoader.DEPS_PACKAGE + ".", deps.classLoader()));
                routes.add(ClassLoaderRouter.Route.of(ModuleLoader.ROOT_PACKAGE + ".", core.classLoader()));
                routes.add(ClassLoaderRouter.Route.of("", new CoreDependencyViewClassLoader(core.classLoader(), core.shared.id())));
                router = ClassLoaderRouter.attach(pluginClassLoader, routes);
                if (scheduleCoroutinesWarmup) {
                    deps.warmupCoroutinesAsync(ModuleLoader.DEPS_PACKAGE + ".kotlinx.coroutines");
                }
                return new Lease(deps, core, router);
            } catch (Throwable ex) {
                closeQuietly(router);
                releaseCore(core);
                releaseDeps(deps);
                if (ex instanceof IOException) throw (IOException) ex;
                if (ex instanceof RuntimeException) throw (RuntimeException) ex;
                throw (Error) ex;
            }
        }

        /**
         * 幂等中止尚未提交的会话，立即释放已申请的 {@code CoreLayer} 与 {@code DepsLayer} 租约。
         */
        public void abort() {
            if (finalized.compareAndSet(false, true)) {
                releaseCore(core);
                releaseDeps(deps);
            }
        }
    }

    /**
     * 已挂载插件的运行期租约：{@link #close()} 幂等摘除路由并释放 {@code CoreLayer}/{@code DepsLayer} 计数。
     */
    public static final class Lease implements AutoCloseable {

        /** 关联的底座依赖层视图。 */
        public final DepsLayer deps;

        /** 关联的框架核层视图。 */
        public final CoreLayer core;

        /** 嫁接到插件类加载器的路由句柄。 */
        public final ClassLoaderRouter.Handle router;

        /** 幂等关闭标记。 */
        private final AtomicBoolean closed = new AtomicBoolean(false);

        /**
         * 构造运行期租约句柄。
         *
         * @param deps   底座依赖层视图
         * @param core   框架核层视图
         * @param router 类加载路由句柄
         */
        Lease(DepsLayer deps, CoreLayer core, ClassLoaderRouter.Handle router) {
            this.deps = deps;
            this.core = core;
            this.router = router;
        }

        /**
         * 幂等还原插件类加载器路由并依次释放框架核层与底座依赖层租约。
         */
        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            closeQuietly(router);
            releaseCore(core);
            releaseDeps(deps);
        }
    }

    /**
     * 全服唯一共享底座依赖层视图（Kotlin / Coroutines / Reflex / ASM 9，固定前缀 {@code taboolib.deps.*}）。
     * <p>
     * 已知且不会处理的边界：{@code DepsLayer} 仅按构件名去重，不记录或校验已挂载的 Kotlin / Coroutines 版本；
     * 常规启动依赖 {@link PluginManifest} Pre-scan 选取全服最高版本，运行期向低版本 Kotlin 热装高版本 Kotlin 插件不受支持（需重启）。
     */
    public static final class DepsLayer {

        /** 底层共享类加载器租约句柄。 */
        public final ClassLoaderRegistry.Lease shared;

        /** 已挂载的底座构件 ID 集合（跨租约视图共享）。 */
        private final Set<String> artifacts;

        /** 协程核心类是否已完成预热（跨租约视图共享）。 */
        private final AtomicBoolean warmed;

        /** 协程异步预热是否已调度（跨租约视图共享，避免后启动插件重复触发）。 */
        private final AtomicBoolean warmupScheduled;

        /**
         * 为新建的底座依赖层构造初始视图。
         *
         * @param shared 底层共享类加载器租约
         */
        DepsLayer(ClassLoaderRegistry.Lease shared) {
            this(shared, Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>()), new AtomicBoolean(false), new AtomicBoolean(false));
        }

        /**
         * 复用已存活底座依赖层的元数据集合，绑定一份新的租约句柄。
         *
         * @param existing 已存活的底座依赖层视图
         * @param shared   新租约对应的共享类加载器租约
         */
        DepsLayer(DepsLayer existing, ClassLoaderRegistry.Lease shared) {
            this(shared, existing.artifacts, existing.warmed, existing.warmupScheduled);
        }

        /**
         * 内部全参构造器。
         *
         * @param shared          底层共享类加载器租约
         * @param artifacts       已挂载构件集合
         * @param warmed          协程预热状态原子标记
         * @param warmupScheduled 协程异步预热调度标记
         */
        private DepsLayer(ClassLoaderRegistry.Lease shared, Set<String> artifacts, AtomicBoolean warmed, AtomicBoolean warmupScheduled) {
            this.shared = shared;
            this.artifacts = artifacts;
            this.warmed = warmed;
            this.warmupScheduled = warmupScheduled;
        }

        /**
         * 返回底层共享 {@link URLClassLoader}。
         *
         * @return 底座依赖层类加载器
         */
        public URLClassLoader classLoader() {
            return shared.loader();
        }

        /**
         * 判断指定构件 ID 是否已挂载至本底座依赖层。
         *
         * @param id 构件标识
         * @return 已挂载返回 {@code true}
         */
        public boolean hasArtifact(String id) {
            return id != null && artifacts.contains(id);
        }

        /**
         * 判断 Kotlin Coroutines 核心调度与异常处理器类是否已完成预热。
         *
         * @return 已预热返回 {@code true}
         */
        public boolean isCoroutinesWarmed() {
            return warmed.get();
        }

        /**
         * 判断 Kotlin Coroutines 核心类异步预热是否已调度。
         *
         * @return 已调度或已完成返回 {@code true}
         */
        public boolean isCoroutinesWarmupScheduled() {
            return warmupScheduled.get() || warmed.get();
        }

        /**
         * 幂等挂载单个底座构件 URL 并记录构件 ID。
         *
         * @param id  构件标识
         * @param url 重定位后的缓存 JAR URL
         * @return 首次追加 URL 时返回 {@code true}
         */
        boolean attachArtifact(String id, URL url) {
            boolean added = url != null && shared.addUrl(url);
            if (id != null && !id.isEmpty()) artifacts.add(id);
            return added;
        }

        /**
         * 在低优先级后台守护线程异步预热 Kotlin Coroutines 核心类，避免主线程启动期支付 {@code FastServiceLoader} 与类定义耗时。
         *
         * @param coroutinesPackage 重定位后的协程根包名
         */
        void warmupCoroutinesAsync(String coroutinesPackage) {
            if (warmed.get() || !warmupScheduled.compareAndSet(false, true)) return;
            Thread t = new Thread(() -> {
                try {
                    warmupCoroutines(coroutinesPackage);
                } catch (Throwable ignored) {
                    warmupScheduled.set(false);
                }
            }, "TabooLib-Coroutines-Warmup");
            t.setDaemon(true);
            t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
            t.start();
        }

        /**
         * 在将线程上下文类加载器切换为底座依赖层后预热 Kotlin Coroutines 核心类，确保 {@code ServiceLoader} 发现共享层内的服务实现。
         *
         * @param coroutinesPackage 重定位后的协程根包名
         * @return 本次实际预热加载的类数量（已预热过时返回 {@code 0}）
         */
        int warmupCoroutines(String coroutinesPackage) {
            if (warmed.get()) return 0;
            URLClassLoader delegate = shared.loader();
            synchronized (delegate) {
                if (warmed.get()) return 0;
                String[] critical = {
                        coroutinesPackage + ".Dispatchers",
                        coroutinesPackage + ".CoroutineExceptionHandler",
                        coroutinesPackage + ".internal.MainDispatcherLoader",
                        coroutinesPackage + ".internal.CoroutineExceptionHandlerImpl_commonKt"
                };
                Thread current = Thread.currentThread();
                ClassLoader prev = current.getContextClassLoader();
                int count = 0;
                try {
                    current.setContextClassLoader(delegate);
                    for (String cls : critical) {
                        try {
                            Class.forName(cls, true, delegate);
                            count++;
                        } catch (ClassNotFoundException ignored) {
                        } catch (Throwable ex) {
                            throw new IllegalStateException("Failed to warm up coroutine class: " + cls, ex);
                        }
                    }
                    warmed.set(true);
                    return count;
                } finally {
                    current.setContextClassLoader(prev);
                }
            }
        }
    }

    /**
     * 同系列共享框架核层视图（全量 {@code taboolib.*} 原包名共享模块）。
     */
    public static final class CoreLayer {

        /** 共享核大代系列标识（如 {@code 6.5}）。 */
        public final String series;

        /** 本层锁定的 TabooLib 版本号。 */
        public final String version;

        /** 本层锁定的 TabooLib 构建号。 */
        public final int build;

        /** 底层共享类加载器租约句柄。 */
        public final ClassLoaderRegistry.Lease shared;

        /** 作为父加载器的共享底座依赖层视图。 */
        public final DepsLayer deps;

        /** 已挂载的 TabooLib 模块名集合（跨租约视图共享）。 */
        private final Set<String> modules;

        /**
         * 为新建的框架核层构造初始视图。
         *
         * @param series  系列标识
         * @param version 锁定的 TabooLib 版本号
         * @param build   锁定的构建号
         * @param shared  底层共享类加载器租约
         * @param deps    父级底座依赖层视图
         */
        CoreLayer(String series, String version, int build, ClassLoaderRegistry.Lease shared, DepsLayer deps) {
            this(series, version, build, shared, deps, Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>()));
        }

        /**
         * 复用已存活框架核层的版本与模块集合，绑定一份新的租约句柄。
         *
         * @param existing 已存活的框架核层视图
         * @param shared   新租约对应的共享类加载器租约
         * @param deps     底座依赖层视图
         */
        CoreLayer(CoreLayer existing, ClassLoaderRegistry.Lease shared, DepsLayer deps) {
            this(existing.series, existing.version, existing.build, shared, deps, existing.modules);
        }

        /**
         * 内部全参构造器。
         *
         * @param series  系列标识
         * @param version 锁定版本号
         * @param build   锁定构建号
         * @param shared  底层共享类加载器租约
         * @param deps    底座依赖层视图
         * @param modules 已挂载模块集合
         */
        private CoreLayer(String series, String version, int build, ClassLoaderRegistry.Lease shared, DepsLayer deps, Set<String> modules) {
            this.series = series;
            this.version = version;
            this.build = build;
            this.shared = shared;
            this.deps = deps;
            this.modules = modules;
        }

        /**
         * 返回底层共享框架核 {@link URLClassLoader}。
         *
         * @return 框架核层类加载器
         */
        public URLClassLoader classLoader() {
            return shared.loader();
        }

        /**
         * 判断指定 TabooLib 模块名是否已挂载至本层。
         *
         * @param moduleId 模块名（如 {@code bukkit-nms}）
         * @return 已挂载返回 {@code true}
         */
        public boolean hasModule(String moduleId) {
            return modules.contains(moduleId);
        }

        /**
         * 返回当前活跃持有本共享框架核层的插件数量。
         *
         * @return 活跃持有者计数
         */
        public int activePluginCount() {
            return shared.holderCount();
        }

        /**
         * 幂等挂载单个 TabooLib 模块缓存 JAR 并登记模块名。
         *
         * @param moduleId 模块名
         * @param jarUrl   重定位后的模块缓存 JAR URL
         * @return 首次追加 URL 时返回 {@code true}
         */
        boolean attachModule(String moduleId, URL jarUrl) {
            if (jarUrl == null) return false;
            boolean added = shared.addUrl(jarUrl);
            if (moduleId != null && !moduleId.isEmpty()) modules.add(moduleId);
            return added;
        }
    }

    /**
     * 内部委托未命中时抛出的无堆栈 {@link ClassNotFoundException}，避免高频层间路由反复采集调用栈。
     */
    private static final class FastClassNotFoundException extends ClassNotFoundException {
        FastClassNotFoundException(String name) {
            super(name);
        }

        @Override
        public Throwable fillInStackTrace() {
            return this;
        }
    }

    /**
     * 位于 {@link CoreLayer} 与 {@link DepsLayer} 之间的快速分流父加载器：
     * - {@code taboolib.deps.*} 直达 {@code DepsLayer}；
     * - {@code taboolib.*}（不含 {@code taboolib.boot.*}）及已登记的重定位三方依赖包直接快速未命中，
     *   省去穿透 {@code DepsLayer} 与服务端加载器及异常堆栈采集；
     * - 标准 JDK / 服务端包直达服务端父加载器，跳过 {@code DepsLayer} 扫描。
     */
    private static final class CoreParentClassLoader extends ClassLoader {
        static {
            ClassLoader.registerAsParallelCapable();
        }

        private static final String DEPS_PREFIX = ModuleLoader.DEPS_PACKAGE + ".";
        private static final String ROOT_PREFIX = ModuleLoader.ROOT_PACKAGE + ".";
        private static final String BOOT_PREFIX = ModuleLoader.ROOT_PACKAGE + ".boot.";
        private static final String DEPS_RES_PREFIX = ModuleLoader.DEPS_PACKAGE.replace('.', '/') + "/";
        private static final String ROOT_RES_PREFIX = ModuleLoader.ROOT_PACKAGE.replace('.', '/') + "/";
        private static final String BOOT_RES_PREFIX = ModuleLoader.ROOT_PACKAGE.replace('.', '/') + "/boot/";

        private final ClassLoader deps;
        private final ClassLoader serverParent;

        CoreParentClassLoader(ClassLoader deps) {
            super(deps);
            this.deps = deps;
            this.serverParent = deps != null ? deps.getParent() : null;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith(DEPS_PREFIX)) {
                return deps.loadClass(name);
            }
            if ((name.startsWith(ROOT_PREFIX) && !name.startsWith(BOOT_PREFIX)) || isCoreRelocatedClass(name)) {
                throw new FastClassNotFoundException(name);
            }
            if (serverParent != null && isServerOrJdkPackage(name)) {
                return serverParent.loadClass(name);
            }
            return deps.loadClass(name);
        }

        @Override
        public URL getResource(String name) {
            if (name == null) {
                return null;
            }
            if (name.startsWith(DEPS_RES_PREFIX)) {
                return deps.getResource(name);
            }
            if (name.startsWith(ROOT_RES_PREFIX) && !name.startsWith(BOOT_RES_PREFIX)) {
                return null;
            }
            if (isCoreRelocatedClass(name.replace('/', '.'))) {
                return null;
            }
            if (serverParent != null && isServerOrJdkResource(name)) {
                return serverParent.getResource(name);
            }
            return deps.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (name == null) {
                return Collections.emptyEnumeration();
            }
            if (name.startsWith(DEPS_RES_PREFIX)) {
                return deps.getResources(name);
            }
            if (name.startsWith(ROOT_RES_PREFIX) && !name.startsWith(BOOT_RES_PREFIX)) {
                return Collections.emptyEnumeration();
            }
            return deps.getResources(name);
        }

        private static boolean isServerOrJdkPackage(String name) {
            return name.startsWith("java.")
                    || name.startsWith("javax.")
                    || name.startsWith("sun.")
                    || name.startsWith("jdk.")
                    || name.startsWith("org.bukkit.")
                    || name.startsWith("net.minecraft.")
                    || name.startsWith("io.papermc.")
                    || name.startsWith("com.mojang.")
                    || name.startsWith("org.spigotmc.")
                    || name.startsWith("com.google.")
                    || name.startsWith("io.netty.")
                    || name.startsWith("it.unimi.dsi.")
                    || name.startsWith("org.slf4j.")
                    || name.startsWith("net.kyori.")
                    || name.startsWith("net.md_5.");
        }

        private static boolean isServerOrJdkResource(String name) {
            return name.startsWith("java/")
                    || name.startsWith("javax/")
                    || name.startsWith("org/bukkit/")
                    || name.startsWith("net/minecraft/")
                    || name.startsWith("io/papermc/")
                    || name.startsWith("com/mojang/")
                    || name.startsWith("org/spigotmc/")
                    || name.startsWith("com/google/")
                    || name.startsWith("io/netty/")
                    || name.startsWith("it/unimi/dsi/");
        }
    }

    /**
     * 阻止共享层向服务端父加载器穿透查找 {@code taboolib.*}（含 {@code taboolib.deps.*}，仅放行 {@code taboolib.boot.*}）。
     */
    private static final class ShieldingParentClassLoader extends ClassLoader {
        static {
            ClassLoader.registerAsParallelCapable();
        }

        /**
         * 构造屏蔽父加载器。
         *
         * @param parent 真实的服务端父加载器
         */
        ShieldingParentClassLoader(ClassLoader parent) {
            super(parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (isShieldedClass(name)) {
                throw new FastClassNotFoundException(name);
            }
            return super.loadClass(name, resolve);
        }

        @Override
        public URL getResource(String name) {
            return isShieldedResource(name) ? null : super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            return isShieldedResource(name) ? Collections.emptyEnumeration() : super.getResources(name);
        }

        /**
         * 判断类名是否属于应被屏蔽的 {@code taboolib.*} 域（放行 {@code taboolib.boot.*}）。
         *
         * @param name 点分全限定类名
         * @return 需要屏蔽穿透时返回 {@code true}
         */
        private static boolean isShieldedClass(String name) {
            return name.startsWith(ModuleLoader.ROOT_PACKAGE + ".") && !name.startsWith(ModuleLoader.ROOT_PACKAGE + ".boot.");
        }

        /**
         * 判断资源路径是否属于应被屏蔽的 {@code taboolib/} 资源或 SPI 声明（放行 {@code taboolib/boot/}）。
         *
         * @param name 斜杠分隔资源路径
         * @return 需要屏蔽穿透时返回 {@code true}
         */
        private static boolean isShieldedResource(String name) {
            return name != null && (name.startsWith("META-INF/services/" + ModuleLoader.ROOT_PACKAGE + ".") || (name.startsWith(ModuleLoader.ROOT_PACKAGE + "/") && !name.startsWith(ModuleLoader.ROOT_PACKAGE + "/boot/")));
        }
    }
}

package taboolib.loader;

import taboolib.boot.ClassLoaderRegistry;
import taboolib.boot.PluginManifest;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 全服共享 {@code :common:common-core} 的运行时加载入口（由各插件内嵌的 {@code taboolib.boot.Launcher} 经 {@code ClassLoaderRegistry} 反射调用）。
 * 签名仅使用纯 JDK 类型，确保插件侧 {@code :common:boot} 与共享核零编译耦合。
 */
public final class RuntimeLoader {

    /**
     * 最近一次加载使用的模块配置（供运行期按需重定位与轻插件补挂模块复用）。
     */
    private static volatile ModuleLoader.Config lastConfig;

    /**
     * 工具类禁止实例化。
     */
    private RuntimeLoader() {
    }

    /**
     * 为运行期按需依赖（{@code RuntimeEnvDependency}）提供 ASM 9 包前缀重定位入口，完成后立即释放临时重定位加载器。
     *
     * @param rawJar      原始未重定位的 JAR 文件
     * @param outJar      输出重定位后的 JAR 文件
     * @param prefixPairs 成对排列的重定位前缀列表（{@code [from1, to1, from2, to2, ...]}）
     * @throws IOException 读取、重定位或写入 JAR 失败时抛出
     */
    public static void relocate(File rawJar, File outJar, List<String> prefixPairs) throws IOException {
        ModuleLoader.Config cfg = lastConfig != null ? lastConfig : ModuleLoader.Config.fromProperties(null, RuntimeLoader.class.getClassLoader());
        try (BytecodeRelocator relocator = BytecodeRelocator.open(Collections.emptyMap(), cfg)) {
            relocator.relocatePrefixPairs(rawJar, outJar, prefixPairs);
        }
    }

    /**
     * 为运行期动态投放的标准 TabooLib 插件 JAR（如 {@code light-plugins/}）按需向已存活的共享 {@code CoreLayer} 补挂缺失模块。
     * 若目标模块均已挂载或未声明额外模块，则 O(1) 零开销返回。
     *
     * @param pluginJar 动态投放的插件 JAR 文件
     * @throws IOException           拉取或重定位缺失模块失败时抛出
     * @throws IllegalStateException 目标插件要求高于当前已挂载共享核的 TabooLib 版本时抛出
     */
    public static void ensureModules(File pluginJar, String series, java.util.Set<String> modules) throws IOException {
        RuntimeLayers.CoreLayer core = RuntimeLayers.findActiveCore(series);
        if (core != null && modules.stream().allMatch(core::hasModule)) return;
        ensureModules(pluginJar);
    }

    public static void ensureModules(File pluginJar) throws IOException {
        if (pluginJar == null || !pluginJar.isFile()) {
            return;
        }
        PluginManifest manifest = PluginManifest.readManifest(pluginJar);
        if (manifest == null || !manifest.isSharedMode() || manifest.modules.isEmpty()) {
            return;
        }
        RuntimeLayers.CoreLayer core = RuntimeLayers.findActiveCore(manifest.series);
        RuntimeLayers.DepsLayer deps = RuntimeLayers.findActiveDeps();
        if (core == null || deps == null) {
            return;
        }
        boolean anyMissing = false;
        for (String mod : manifest.modules) {
            if (!core.hasModule(mod)) {
                anyMissing = true;
                break;
            }
        }
        if (!anyMissing) {
            return;
        }
        if (PluginManifest.compareVersion(manifest.version, manifest.build, core.version, core.build) > 0) {
            throw new IllegalStateException("REFUSE_SPLIT_RUNTIME: light plugin '" + manifest.pluginId + "' requires " + manifest.version + " > mounted " + core.version + " for series " + manifest.series + ".");
        }
        ModuleLoader.Config cfg = lastConfig != null ? lastConfig : ModuleLoader.Config.fromProperties(null, RuntimeLoader.class.getClassLoader());
        RuntimeLayers.Session session = new RuntimeLayers.Session(manifest, deps, core);
        ModuleLoader.Prepared prepared = ModuleLoader.prepare(manifest, PluginManifest.MergedManifest.EMPTY, session, cfg);
        synchronized (deps.classLoader()) {
            for (Map.Entry<String, File> e : prepared.depJars.entrySet()) {
                deps.attachArtifact(e.getKey(), e.getValue().toURI().toURL());
            }
        }
        synchronized (core.classLoader()) {
            for (Map.Entry<String, File> e : prepared.coreJars.entrySet()) {
                core.attachModule(e.getKey(), e.getValue().toURI().toURL());
            }
        }
    }

    /**
     * 单向加载流程：读清单与目录合并清单 → 校验门禁申请共享层会话 → 备齐全部共享磁盘 JAR → 一次性挂载路由，返回 3 元纯 JDK 数组：
     * {@code [AutoCloseable lease, String pluginId, String pluginPackage]}。
     *
     * @param pluginJar      当前插件源 JAR 文件
     * @param pluginsDir     服务端插件目录
     * @param pluginCl       插件类加载器
     * @param serverParent   服务端共享父加载器
     * @param pluginId       期望的插件 ID（为空时回退清单中的 {@code plugin-id}）
     * @param entryClassName 插件入口类全限定名（用于推导业务根包）
     * @param envOverrides   由 {@code Launcher} 合并传入的环境覆盖属性
     * @return 三元结果数组：{@code [lease, resolvedPluginId, pluginPackage]}
     * @throws IOException 读取清单、下载或重定位模块失败时抛出
     */
    @SuppressWarnings("unused")
    public static Object[] load(File pluginJar, File pluginsDir, ClassLoader pluginCl, ClassLoader serverParent, String pluginId, String entryClassName, Properties envOverrides) throws IOException {
        PluginManifest manifest = PluginManifest.load(pluginsDir, pluginCl, pluginJar, envOverrides);
        PluginManifest.MergedManifest merged = PluginManifest.getOrScan(pluginsDir, manifest.series, envOverrides);
        String pluginPkg = manifest.resolvePackage(entryClassName);
        ModuleLoader.Config cfg = ModuleLoader.Config.fromProperties(envOverrides, pluginCl);
        lastConfig = cfg;

        RuntimeLayers.Session session = RuntimeLayers.openSession(manifest, merged, serverParent, envOverrides);
        try {
            ModuleLoader.Prepared prepared = ModuleLoader.prepare(manifest, merged, session, cfg);
            String resolvedId = (pluginId != null && !pluginId.trim().isEmpty()) ? pluginId.trim() : manifest.pluginId;
            RuntimeLayers.Lease lease = session.commit(prepared, pluginCl);
            return new Object[]{lease, resolvedId, pluginPkg};
        } catch (Throwable ex) {
            session.abort();
            if (ex instanceof IOException) throw (IOException) ex;
            if (ex instanceof RuntimeException) throw (RuntimeException) ex;
            throw (Error) ex;
        }
    }

    /**
     * 仅用于测试环境清理缓存、共享运行时层状态与残留的 {@code taboolib:} 共享类加载器。
     */
    public static void resetForTesting() {
        lastConfig = null;
        PluginManifest.clearCache();
        ModuleLoader.clearCaches();
        RuntimeLayers.clearState();
        ClassLoaderRegistry.forceCloseAll("taboolib:");
    }
}

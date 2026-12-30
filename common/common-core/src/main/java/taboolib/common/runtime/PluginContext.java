package taboolib.common.runtime;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import taboolib.common.LifeCycle;
import taboolib.common.LifeCycleTask;
import taboolib.common.TabooLib;

import java.io.File;
import java.util.*;
import java.util.function.Supplier;

/**
 * 插件作用域微内核上下文（线程安全）。
 * <p>
 * 仅承载四项内核原语：插件身份、生命周期队列、基于 {@link ContextKey} 的类型安全作用域存储，
 * 以及卸载时统一逆序回收与清理的 {@link #close()} 契约。
 * 各上层模块（如 PlatformFactory、ConfigLoader、Listener、ProjectScanner）各自声明私有的
 * {@link ContextKey} 存放单插件状态，绝不污染内核。
 */
public final class PluginContext implements AutoCloseable {

    /** 插件逻辑唯一标识（通常对应 {@code plugin.yml} 或清单中的 {@code plugin-id}）。 */
    private final String pluginId;

    /** 插件版本号（默认 {@code "0.0.0"}）。 */
    private volatile String pluginVersion = "0.0.0";

    /** 插件运行数据目录（如 {@code plugins/<PluginName>}）。 */
    private volatile File dataFolder;

    /** 插件源 JAR 文件。 */
    private volatile File jarFile;

    /** 插件业务根包名（可选，供字节码代理等按包扫描）。 */
    private volatile String pluginPackage;

    /** 宿主父上下文（普通顶级插件为 {@code null}，轻插件/子模块指向其宿主上下文，关闭时置空）。 */
    private volatile PluginContext parent;

    /** 插件主类加载器（关闭时置空以允许热卸载完整 GC）。 */
    private volatile ClassLoader pluginClassLoader;

    /** 底层平台原生插件实例（如 Bukkit 的 {@code Plugin}，关闭时置空）。 */
    private volatile Object nativePlugin;

    /** 当前已推进到的生命周期阶段。 */
    private volatile LifeCycle currentLifeCycle = LifeCycle.NONE;

    /** 是否已中止当前插件的生命周期执行流程。 */
    private volatile boolean stopped = false;

    /** 按生命周期阶段分组的待执行任务队列。 */
    private final Map<LifeCycle, List<LifeCycleTask>> lifeCycleTasks = Collections.synchronizedMap(new EnumMap<>(LifeCycle.class));

    /** 作用域管理 ContextKey 数据及其清理动作，所有写入与卸载共用同一把锁。 */
    private final ContextScope scope;

    /** 除主类加载器外通过 {@link #attachClassLoader(ClassLoader)} 额外绑定的附属类加载器列表。 */
    private final List<ClassLoader> boundClassLoaders = new ArrayList<>();

    /**
     * 构造必填参数齐全的插件微内核上下文，并自动登记主类加载器映射；
     * 可选属性（版本号、数据目录、源 JAR、业务根包、父上下文）通过链式配置方法补充，
     * 入口壳与同系列更高版本共享核之间仅需追加链式方法即可保持二进制兼容。
     *
     * @param nativePlugin      底层平台原生插件实例（非 {@code null}）
     * @param pluginId          插件唯一标识（非 {@code null}）
     * @param pluginClassLoader 插件主类加载器（非 {@code null}）
     */
    public PluginContext(Object nativePlugin, String pluginId, ClassLoader pluginClassLoader) {
        this(
                Objects.requireNonNull(pluginId, "pluginId"),
                "0.0.0",
                null,
                null,
                Objects.requireNonNull(pluginClassLoader, "pluginClassLoader"),
                Objects.requireNonNull(nativePlugin, "nativePlugin"),
                null
        );
    }

    /**
     * 构造顶级独立插件的微内核上下文，并自动将主类加载器注册到 {@link TabooLib} 上下文索引。
     *
     * @param pluginId          插件唯一标识
     * @param pluginVersion     插件版本号
     * @param dataFolder        插件数据目录
     * @param jarFile           插件源 JAR 文件
     * @param pluginClassLoader 插件主类加载器（非 {@code null} 时自动登记反查表）
     * @param nativePlugin      底层平台原生插件对象
     */
    public PluginContext(String pluginId, String pluginVersion, File dataFolder, File jarFile, ClassLoader pluginClassLoader, Object nativePlugin) {
        this(pluginId, pluginVersion, dataFolder, jarFile, pluginClassLoader, nativePlugin, null);
    }

    /**
     * 构造插件或子模块（轻插件）的微内核上下文，并自动登记主类加载器映射。
     *
     * @param pluginId          插件唯一标识
     * @param pluginVersion     插件版本号
     * @param dataFolder        插件数据目录
     * @param jarFile           插件源 JAR 文件
     * @param pluginClassLoader 插件主类加载器
     * @param nativePlugin      底层平台原生插件对象
     * @param parent            宿主父上下文（独立顶级插件传 {@code null}）
     */
    public PluginContext(
            String pluginId,
            String pluginVersion,
            File dataFolder,
            File jarFile,
            ClassLoader pluginClassLoader,
            Object nativePlugin,
            @Nullable PluginContext parent
    ) {
        this.pluginId = pluginId;
        this.scope = new ContextScope(pluginId);
        this.pluginVersion = pluginVersion != null ? pluginVersion : "0.0.0";
        this.dataFolder = dataFolder;
        this.jarFile = jarFile;
        this.pluginClassLoader = pluginClassLoader;
        this.nativePlugin = nativePlugin;
        this.parent = parent;
        if (pluginClassLoader != null) {
            TabooLib.registerContext(pluginClassLoader, this);
        }
    }

    /**
     * 设置插件版本号，传入 {@code null} 时保留当前值。
     *
     * @param pluginVersion 插件版本号
     * @return 当前上下文实例（便于链式配置）
     */
    public PluginContext pluginVersion(@Nullable String pluginVersion) {
        if (pluginVersion != null) {
            this.pluginVersion = pluginVersion;
        }
        return this;
    }

    /**
     * 设置插件运行数据目录。
     *
     * @param dataFolder 插件数据目录
     * @return 当前上下文实例
     */
    public PluginContext dataFolder(@Nullable File dataFolder) {
        this.dataFolder = dataFolder;
        return this;
    }

    /**
     * 设置插件源 JAR 文件。
     *
     * @param jarFile 插件源 JAR 文件
     * @return 当前上下文实例
     */
    public PluginContext jarFile(@Nullable File jarFile) {
        this.jarFile = jarFile;
        return this;
    }

    /**
     * 设置插件业务根包名。
     *
     * @param pluginPackage 插件业务根包名
     * @return 当前上下文实例
     */
    public PluginContext pluginPackage(@Nullable String pluginPackage) {
        String previous;
        synchronized (scope) {
            scope.requireOpen();
            previous = this.pluginPackage;
            this.pluginPackage = pluginPackage;
        }

        // Holder 绑定可能触发类加载，必须在锁外执行。期间若发生卸载或换包，撤回迟到的绑定。
        ClassLoader loader = pluginClassLoader;
        if (!Objects.equals(previous, pluginPackage)) {
            TabooLib.unbindContextHolder(loader, previous, this);
        }
        TabooLib.bindContextHolder(loader, pluginPackage, this);
        if (isClosed() || !Objects.equals(this.pluginPackage, pluginPackage)) {
            TabooLib.unbindContextHolder(loader, pluginPackage, this);
        }
        return this;
    }

    /**
     * 设置宿主父上下文（仅由轻插件/子模块容器设置以区分顶级平台插件）。
     *
     * @param parent 宿主父上下文
     * @return 当前上下文实例
     */
    public PluginContext parent(@Nullable PluginContext parent) {
        synchronized (scope) {
            scope.requireOpen();
            this.parent = parent;
        }
        return this;
    }

    /**
     * 获取插件业务根包名（未显式设置时返回 {@code null}）。
     *
     * @return 业务根包名或 {@code null}
     */
    @Nullable
    public String getPluginPackage() {
        return pluginPackage;
    }

    /**
     * 获取宿主父上下文；普通顶级插件返回 {@code null}，由宿主插件挂载的热拔插轻模块返回其宿主上下文。
     *
     * @return 宿主父上下文或 {@code null}
     */
    @Nullable
    public PluginContext getParent() {
        return parent;
    }

    /**
     * 判断当前上下文是否属于宿主插件托管的子模块（非独立平台插件）。
     *
     * @return 为子模块（轻插件）上下文时返回 {@code true}
     */
    public boolean isChild() {
        return parent != null;
    }

    /**
     * 额外将插件的隔离模块加载器等附属 {@link ClassLoader} 绑定到本上下文（随 {@link #close()} 自动解绑）。
     *
     * @param classLoader 待绑定的附属类加载器（为 {@code null} 或上下文已关闭时忽略）
     */
    public void attachClassLoader(@Nullable ClassLoader classLoader) {
        synchronized (scope) {
            if (classLoader == null || isClosed()) {
                return;
            }
            boundClassLoaders.add(classLoader);
            TabooLib.registerContext(classLoader, this);
        }
    }

    /**
     * 获取插件唯一标识（通常对应 {@code plugin.yml} / manifest 中的插件名）。
     *
     * @return 插件逻辑 ID
     */
    public String getPluginId() {
        return pluginId;
    }

    /**
     * 获取插件版本号。
     *
     * @return 插件版本号
     */
    public String getPluginVersion() {
        return pluginVersion;
    }

    /**
     * 获取插件数据目录（如 {@code plugins/<PluginName>}）。
     *
     * @return 插件数据目录
     */
    public File getDataFolder() {
        return dataFolder;
    }

    /**
     * 获取插件对应的本体 JAR 文件。
     *
     * @return 插件源 JAR 文件
     */
    public File getJarFile() {
        return jarFile;
    }

    /**
     * 获取插件所属的类加载器；{@link #close()} 后被置空以释放强引用。
     *
     * @return 插件主类加载器（关闭后为 {@code null}）
     */
    public ClassLoader getPluginClassLoader() {
        return pluginClassLoader;
    }

    /**
     * 获取底层平台原生插件实例（如 Bukkit 的 {@code org.bukkit.plugin.Plugin}）；
     * {@link #close()} 后将被置空以防卸载泄漏。
     *
     * @return 原生平台插件实例（关闭后为 {@code null}）
     */
    public Object getNativePlugin() {
        return nativePlugin;
    }

    /**
     * 获取当前已推进到的生命周期阶段。
     *
     * @return 当前生命周期阶段
     */
    public LifeCycle getCurrentLifeCycle() {
        return currentLifeCycle;
    }

    /**
     * 更新当前生命周期阶段（由内核生命周期调度器维护）。
     *
     * @param lifeCycle 新的生命周期阶段
     */
    public void setCurrentLifeCycle(LifeCycle lifeCycle) {
        this.currentLifeCycle = lifeCycle;
    }

    /**
     * 判断当前插件的 TabooLib 加载与生命周期流程是否已中止。
     *
     * @return 已中止返回 {@code true}
     */
    public boolean isStopped() {
        return stopped;
    }

    /**
     * 标记中止或恢复当前插件的生命周期流程。
     *
     * @param stopped 是否中止生命周期执行
     */
    public void setStopped(boolean stopped) {
        this.stopped = stopped;
    }

    /**
     * 向指定生命周期阶段注册延迟任务；若该阶段已过去则立即执行。
     *
     * @param lifeCycle 目标生命周期阶段
     * @param priority  执行优先级（数值越小越先执行）
     * @param runnable  待执行任务
     */
    public void registerLifeCycleTask(LifeCycle lifeCycle, int priority, final Runnable runnable) {
        synchronized (lifeCycleTasks) {
            scope.requireOpen();
            if (currentLifeCycle.ordinal() < lifeCycle.ordinal()) {
                List<LifeCycleTask> pending = lifeCycleTasks.computeIfAbsent(lifeCycle, k -> new ArrayList<>());
                pending.add(new LifeCycleTask() {
                    @Override
                    public int priority() {
                        return priority;
                    }

                    @Override
                    public void run() {
                        runnable.run();
                    }
                });
                return;
            }
        }

        // 目标阶段已到达，在队列锁外执行插件代码。
        runnable.run();
    }

    /**
     * 取出并清空指定生命周期阶段的全部待执行任务（按优先级升序排列）。
     *
     * @param lifeCycle 目标生命周期阶段
     * @return 按优先级升序排列的任务列表（无任务时返回空列表）
     */
    public List<LifeCycleTask> drainLifeCycleTasks(LifeCycle lifeCycle) {
        List<LifeCycleTask> removed = lifeCycleTasks.remove(lifeCycle);
        if (removed == null || removed.isEmpty()) {
            return Collections.<LifeCycleTask>emptyList();
        }
        removed.sort(Comparator.comparingInt(LifeCycleTask::priority));
        return removed;
    }

    /**
     * 读取指定 {@link ContextKey} 对应的作用域值，不存在时返回 {@code null}。
     *
     * @param <T> 值类型
     * @param key 作用域槽位键
     * @return 对应值或 {@code null}
     */
    @Nullable
    public <T> T get(@NotNull ContextKey<T> key) {
        return scope.get(key);
    }

    /**
     * 读取指定 {@link ContextKey} 对应的作用域值；不存在时通过 {@code supplier} 创建并原子写入。
     * 工厂调用在桶锁外执行，支持嵌套调用其他键的 {@code getOrPut}。
     *
     * @param <T>      值类型
     * @param key      作用域槽位键
     * @param supplier 缺失时的值工厂（返回值不可为 {@code null}）
     * @return 已存在或新创建的非空作用域值
     */
    @NotNull
    public <T> T getOrPut(@NotNull ContextKey<T> key, @NotNull Supplier<? extends T> supplier) {
        return scope.getOrPut(key, supplier);
    }

    /** 同一上下文的单例工厂串行执行，可嵌套初始化其他键，禁止等待其他初始化线程。 */
    public <T> T getOrCreateOnce(ContextKey<T> key, Supplier<? extends T> factory) {
        return scope.getOrCreateOnce(key, factory);
    }

    /** 独占资源键。创建成功后与关闭回调一起发布，卸载期间迟到的资源立即释放。 */
    public <T extends AutoCloseable> T getOrCreateResource(ContextKey<T> key, Supplier<? extends T> factory) {
        return scope.getOrCreateResource(key, factory);
    }

    /**
     * 写入或覆盖指定 {@link ContextKey} 的作用域值，返回旧值（无旧值时为 {@code null}）。
     *
     * @param <T>   值类型
     * @param key   作用域槽位键
     * @param value 待写入值
     * @return 先前关联的旧值或 {@code null}
     */
    @Nullable
    public <T> T put(@NotNull ContextKey<T> key, @NotNull T value) {
        return scope.put(key, value);
    }

    /**
     * 仅在指定 {@link ContextKey} 尚无值时写入，返回已存在的旧值（写入成功时为 {@code null}）。
     *
     * @param <T>   值类型
     * @param key   作用域槽位键
     * @param value 待写入值
     * @return 已存在的旧值；首次写入成功时返回 {@code null}
     */
    @Nullable
    public <T> T putIfAbsent(@NotNull ContextKey<T> key, @NotNull T value) {
        return scope.putIfAbsent(key, value);
    }

    /**
     * 移除并返回指定 {@link ContextKey} 对应的作用域值。
     *
     * @param <T> 值类型
     * @param key 作用域槽位键
     * @return 被移除的旧值或 {@code null}
     */
    @Nullable
    public <T> T remove(@NotNull ContextKey<T> key) {
        return scope.remove(key);
    }

    /**
     * 注册随插件卸载一起释放的资源，并返回可 O(1) 摘除的句柄；若上下文已关闭则立即关闭该资源并返回空句柄。
     * <p>
     * 适用于可能在插件运行期间提前结束的动态资源（监听器、任务、连接、订阅、会话等）：
     * 调用方必须在资源结束时调用返回句柄的 {@link AutoCloseable#close()}，
     * 以摘除注册并立即断开强引用（该操作不会执行原 {@code closeable}，幂等且线程安全）。
     * <p>
     * 若资源属于“每插件只需注册一次”的长生命周期清理钩子，请使用 {@link #registerCloseableOnce(Object, AutoCloseable)}。
     *
     * @param closeable 待托管的可关闭资源（为 {@code null} 时忽略并返回空句柄）
     * @return 用于提前注销该注册项的句柄
     */
    @NotNull
    public AutoCloseable registerCloseable(@Nullable AutoCloseable closeable) {
        return scope.register(closeable);
    }

    /**
     * 按键幂等注册随插件卸载一起释放的单例清理资源：同一 {@code key} 在当前上下文生命周期内最多只会挂载一次。
     * <p>
     * 适用于插件级单例服务与按插件聚合的清理表，避免在高频路径反复累积强引用节点；
     * 若上下文已关闭，则立即关闭 {@code closeable} 并返回 {@code false}。
     *
     * @param key       去重键（推荐传入静态 {@link ContextKey}、服务类 {@link Class} 或静态常量对象，不可为 {@code null}）
     * @param closeable 待托管的可关闭资源（为 {@code null} 时忽略并返回 {@code false}）
     * @return 本次调用实际完成挂载返回 {@code true}；若该 {@code key} 已挂载、参数为空或上下文已关闭则返回 {@code false}
     */
    public boolean registerCloseableOnce(@NotNull Object key, @Nullable AutoCloseable closeable) {
        return scope.registerOnce(key, closeable);
    }

    /**
     * 返回当前尚未摘除且尚未关闭的托管回调数量（用于泄漏检测与运维诊断）。
     *
     * @return 当前挂载的关闭回调数量
     */
    public int getCloseableCount() {
        return scope.closeableCount();
    }

    /**
     * 按回调实现类统计当前仍挂载的关闭节点。
     * <p>
     * 只在查询和高水位告警时扫描，正常注册不采集堆栈，也不额外持有回调或类加载器。
     * 同一个实现类可能来自多个调用点，数量表示活跃节点数，不能直接认定为泄漏。
     *
     * @param limit 最多返回的来源数量，必须大于零
     * @return 按数量降序排列的快照，数量相同时按类名排序
     */
    @NotNull
    public Map<String, Integer> topCloseableSources(int limit) {
        return scope.topCloseableSources(limit);
    }

    /** 开始关闭后返回本次卸载报告，尚未关闭时返回 null。 */
    public CloseReport getCloseReport() {
        return scope.report();
    }

    /**
     * 判断当前上下文是否已关闭。
     *
     * @return 已关闭返回 {@code true}
     */
    public boolean isClosed() {
        return scope.report() != null;
    }

    /**
     * 幂等关闭上下文：逆序关闭全部已注册资源、清空生命周期队列与所有 {@link ContextKey} 槽位，
     * 并断开对原生插件实例及类加载器的强引用以保证热卸载可被完整 GC。
     */
    @Override
    public void close() {
        CloseReport report = scope.close(pluginClassLoader);
        if (report == null) {
            return;
        }

        unbindClassLoaders();
        lifeCycleTasks.clear(); // 丢弃未到达阶段的任务
        releasePluginReferences();
        report.finish();
    }

    /** 清理回调执行完毕后，解除打包生成的 Holder 以及主、附属加载器的上下文绑定。 */
    private void unbindClassLoaders() {
        TabooLib.unbindContextHolder(pluginClassLoader, pluginPackage, this);
        TabooLib.unregisterContext(pluginClassLoader, this);
        for (ClassLoader loader : boundClassLoaders) {
            TabooLib.unregisterContext(loader, this);
        }
        boundClassLoaders.clear();
    }

    /** 主动断开对插件原生对象、父上下文与类加载器的强引用，确保热卸载后可被完整 GC。 */
    private void releasePluginReferences() {
        nativePlugin = null;
        pluginClassLoader = null;
        parent = null;
    }
}

package taboolib.common;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import taboolib.boot.Environment;
import taboolib.common.runtime.ContextKey;
import taboolib.common.runtime.MissingPluginContextException;
import taboolib.common.runtime.PluginContext;
import taboolib.common.runtime.ScopedContext;

import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * TabooLib
 * taboolib.common.TabooLib
 * <p>
 * 6.5.0 单轨微内核：所有单插件生命周期状态（isStopped / currentLifeCycle / awakenedClasses / lifeCycleTasks）
 * 均严格收口于 {@link PluginContext}，移除静默 {@code DEFAULT_CONTEXT} 回退，无上下文调用立即 Fail-Fast。
 * <p>
 * 上下文解析采用两级路径：
 * <ol>
 *   <li>快路径（Kotlin {@code inline} API）：调用点经 {@code MethodHandles.lookup().lookupClass()} 传入调用方 {@code Class<?>}，
 *       通过 {@link ClassValue} O(1) 命中其所属 {@code PluginClassLoader} 绑定的 {@link PluginContext}；</li>
 *   <li>线程上下文路径（共享核内部或同步/异步传播回调）：读取 {@link ScopedContext#currentOrNull()}。</li>
 * </ol>
 *
 * @author sky
 * @since 2021/6/15 2:45 下午
 */
public class TabooLib {

    /** 静态工具门面类的默认构造器（无需实例化）。 */
    public TabooLib() {
    }

    /** 保护 {@link #LOADER_CONTEXTS} 并发读写的互斥锁。 */
    private static final Object LOADER_CONTEXT_LOCK = new Object();

    /** 插件类加载器到其上下文槽位的弱键映射，避免阻止卸载后的类加载器被 GC。 */
    private static final WeakHashMap<ClassLoader, AtomicReference<PluginContext>> LOADER_CONTEXTS = new WeakHashMap<>();

    /** 非插件类加载器（如共享核或服务端父链）共用的永久空槽位哨兵。 */
    private static final AtomicReference<PluginContext> EMPTY_CONTEXT_SLOT = new AtomicReference<>();

    /** 按调用方 {@link Class} O(1) 缓存其所属类加载器上下文槽位的 {@link ClassValue} 快路径。 */
    private static final ClassValue<AtomicReference<PluginContext>> CALLER_CONTEXT = new ClassValue<AtomicReference<PluginContext>>() {
        @Override
        protected AtomicReference<PluginContext> computeValue(Class<?> type) {
            ClassLoader cl = type.getClassLoader();
            if (!isRegistrablePluginLoader(cl)) {
                return EMPTY_CONTEXT_SLOT;
            }
            synchronized (LOADER_CONTEXT_LOCK) {
                return LOADER_CONTEXTS.computeIfAbsent(cl, k -> new AtomicReference<>());
            }
        }
    };

    /**
     * 类查找器：共享模式下优先委托当前 PluginContext 的插件 ClassLoader（使 L2 共享核可按当前插件的 depend/softdepend
     * 规则解析其他插件类），找不到时回退 TabooLib 自身加载器；Bukkit/Paper 平台可通过 {@link #setClassFinder(ClassFinder, PluginContext)}
     * 为各自上下文安装平台级重映射查找器。
     */
    private static ClassFinder classFinder = new ClassFinder() {

        @Override
        public Class<?> getClass(String name) throws ClassNotFoundException {
            return getClass(name, true);
        }

        @Override
        public Class<?> getClass(String name, boolean initialize) throws ClassNotFoundException {
            PluginContext current = activeContextOrNull();
            ClassLoader pluginLoader = current != null ? current.getPluginClassLoader() : null;
            if (pluginLoader != null && pluginLoader != TabooLib.class.getClassLoader()) {
                try {
                    return Class.forName(name, initialize, pluginLoader);
                } catch (ClassNotFoundException ignored) {
                }
            }
            return Class.forName(name, initialize, TabooLib.class.getClassLoader());
        }

        @Override
        public Class<?> getClass(String name, boolean initialize, ClassLoader classLoader) throws ClassNotFoundException {
            return Class.forName(name, initialize, classLoader);
        }
    };

    /**
     * 判断给定类加载器是否允许绑定到单插件上下文：排除 {@code null}、共享核自身加载器及其全部祖先父链，防止跨插件串用。
     *
     * @param cl 待校验类加载器
     * @return 属于独立插件类加载器时返回 {@code true}
     */
    private static boolean isRegistrablePluginLoader(@Nullable ClassLoader cl) {
        if (cl == null) {
            return false;
        }
        ClassLoader kernelLoader = TabooLib.class.getClassLoader();
        if (cl == kernelLoader) {
            return false;
        }
        for (ClassLoader parent = kernelLoader != null ? kernelLoader.getParent() : null; parent != null; parent = parent.getParent()) {
            if (cl == parent) {
                return false;
            }
        }
        return true;
    }

    /**
     * 将插件的 {@code PluginClassLoader} 绑定到其 {@link PluginContext}。
     * 共享核及宿主父链加载器会被自动忽略，防止跨插件串用。
     *
     * @param classLoader 待绑定的插件类加载器
     * @param ctx         目标插件上下文
     */
    public static void registerContext(@Nullable ClassLoader classLoader, @Nullable PluginContext ctx) {
        if (ctx == null || !isRegistrablePluginLoader(classLoader)) {
            return;
        }
        synchronized (LOADER_CONTEXT_LOCK) {
            LOADER_CONTEXTS.computeIfAbsent(classLoader, k -> new AtomicReference<>()).set(ctx);
        }
    }

    /**
     * 在插件卸载关闭时解除指定类加载器到 {@link PluginContext} 的绑定，确保热卸载零强引用残留、可完整 GC。
     *
     * @param classLoader 待解绑的插件类加载器
     * @param ctx         期望解绑的上下文（为 {@code null} 时无条件清空，否则按 CAS 校验解绑）
     */
    public static void unregisterContext(@Nullable ClassLoader classLoader, @Nullable PluginContext ctx) {
        if (classLoader == null) {
            return;
        }
        synchronized (LOADER_CONTEXT_LOCK) {
            AtomicReference<PluginContext> slot = LOADER_CONTEXTS.get(classLoader);
            if (slot == null) {
                return;
            }
            if (ctx == null) {
                slot.set(null);
            } else {
                slot.compareAndSet(ctx, null);
            }
        }
    }

    /**
     * 若插件 JAR 内存在构建期生成的 {@code <pluginPackage>.boot.PluginContextHolder}（且归属指定类加载器），
     * 在启动时绑定唯一 {@link PluginContext}，供字节码折叠后的插件调用点零反查直读。
     *
     * @param classLoader   插件类加载器
     * @param pluginPackage 插件业务根包名
     * @param ctx           目标插件上下文
     */
    public static void bindContextHolder(@Nullable ClassLoader classLoader, @Nullable String pluginPackage, @Nullable PluginContext ctx) {
        if (ctx == null || pluginPackage == null || pluginPackage.isEmpty() || !isRegistrablePluginLoader(classLoader)) {
            return;
        }
        invokeContextHolder(classLoader, pluginPackage, "bind", ctx);
    }

    /**
     * 在插件卸载关闭时解除 {@code <pluginPackage>.boot.PluginContextHolder} 的上下文强引用。
     *
     * @param classLoader   插件类加载器
     * @param pluginPackage 插件业务根包名
     * @param ctx           期望解绑的插件上下文
     */
    public static void unbindContextHolder(@Nullable ClassLoader classLoader, @Nullable String pluginPackage, @Nullable PluginContext ctx) {
        if (classLoader == null || pluginPackage == null || pluginPackage.isEmpty()) {
            return;
        }
        invokeContextHolder(classLoader, pluginPackage, "unbind", ctx);
    }

    private static void invokeContextHolder(ClassLoader classLoader, String pluginPackage, String methodName, @Nullable PluginContext ctx) {
        try {
            Class<?> holder = Class.forName(pluginPackage + ".boot.PluginContextHolder", false, classLoader);
            // 仅绑定由该插件自身类加载器定义的 Holder，防止轻插件或同服插件误写宿主/其他插件槽位
            if (holder.getClassLoader() != classLoader) {
                return;
            }
            holder.getMethod(methodName, PluginContext.class).invoke(null, ctx);
        } catch (ClassNotFoundException | NoClassDefFoundError | NoSuchMethodException ignored) {
            // 未经新构建插件打包的旧包或单测无此 Holder，回退 CALLER_CONTEXT / ScopedContext
        } catch (Throwable ex) {
            warning("Failed to " + methodName + " PluginContextHolder for " + pluginPackage + ": " + ex);
        }
    }

    /**
     * 根据调用方 {@code Class<?>} 解析 {@link PluginContext}（供 Kotlin {@code inline} API 经 {@code MethodHandles.lookup().lookupClass()} 调用）。
     * 优先按调用方所属类加载器 O(1) 词法命中，其次回退线程局部 {@link ScopedContext}。
     *
     * @param caller 调用方类对象（可为 {@code null}）
     * @return 解析得到的插件上下文，未命中时返回 {@code null}
     */
    @Nullable
    public static PluginContext contextOfOrNull(@Nullable Class<?> caller) {
        if (caller != null) {
            PluginContext direct = CALLER_CONTEXT.get(caller).get();
            if (direct != null && !direct.isClosed()) {
                return direct;
            }
        }
        return ScopedContext.currentOrNull();
    }

    /**
     * 解析插件会话写入者。仅共享核及父加载器可使用线程上下文；独立插件解绑后的迟到写入
     * 必须失败，不能通过打包生成的 Holder 回退到触发此次调用的宿主。
     *
     * @param caller 内联写入点通过 {@code MethodHandles.lookup().lookupClass()} 取得的类
     * @return 负责条目卸载的插件上下文
     * @throws MissingPluginContextException 调用插件未绑定或已经关闭
     */
    @NotNull
    public static PluginContext requireSessionOwner(@NotNull Class<?> caller) {
        AtomicReference<PluginContext> slot = CALLER_CONTEXT.get(caller);
        PluginContext owner = slot == EMPTY_CONTEXT_SLOT ? ScopedContext.currentOrNull() : slot.get();
        if (owner == null || owner.isClosed()) {
            throw new MissingPluginContextException("Plugin session write from " + caller.getName());
        }
        return owner;
    }

    /**
     * 解析单值插件会话的写入归属：值自身属于与声明方不同的独立插件时直接按值所属插件绑定
     * （避免轻插件对象滞留宿主导致类加载器泄漏），已卸载则立即失败；值属于声明方或共享/JDK 类时
     * 优先采用当前线程的 {@link ScopedContext}。
     *
     * @param valueClass  写入值的运行时类
     * @param holderClass 声明该委托属性的类（未知时可为 {@code null}）
     * @return 负责条目卸载的插件上下文
     * @throws MissingPluginContextException 值所属插件已卸载或当前无可用插件上下文
     */
    @NotNull
    public static PluginContext requireSessionOwner(@NotNull Class<?> valueClass, @Nullable Class<?> holderClass) {
        AtomicReference<PluginContext> valueSlot = CALLER_CONTEXT.get(valueClass);
        if (valueSlot != EMPTY_CONTEXT_SLOT) {
            PluginContext valueOwner = valueSlot.get();
            if (valueOwner == null || valueOwner.isClosed()) {
                throw new MissingPluginContextException("Plugin session write with unloaded value class " + valueClass.getName());
            }
            AtomicReference<PluginContext> holderSlot = holderClass != null ? CALLER_CONTEXT.get(holderClass) : EMPTY_CONTEXT_SLOT;
            if (holderSlot != valueSlot) {
                return valueOwner;
            }
            PluginContext current = ScopedContext.currentOrNull();
            if (current != null && !current.isClosed()) {
                return current;
            }
            return valueOwner;
        }
        return requireSessionOwner(valueClass);
    }

    /**
     * 根据调用方 {@code Class<?>} 获取生效的 {@link PluginContext}；未找到时立即 Fail-Fast 抛出 {@link MissingPluginContextException}。
     *
     * @param caller 调用方类对象
     * @return 生效的插件上下文（非 {@code null}）
     */
    @NotNull
    public static PluginContext contextOf(@Nullable Class<?> caller) {
        PluginContext ctx = contextOfOrNull(caller);
        if (ctx == null) {
            throw new MissingPluginContextException("TabooLib.contextOf(" + (caller != null ? caller.getName() : "null") + ")");
        }
        return ctx;
    }

    /**
     * 编译期插件上下文占位入口：由 {@code taboolib-gradle-plugin} 在打包时折叠为插件自有的
     * {@code <pluginPkg>.boot.PluginContextHolder.require()}；未经打包插件处理的场景回退 {@link #activeContext()}。
     *
     * @return 当前插件上下文（非 {@code null}）
     */
    @NotNull
    public static PluginContext callerContext() {
        return activeContext();
    }

    /**
     * 编译期可空插件上下文占位入口：由 {@code taboolib-gradle-plugin} 打包时折叠为
     * {@code <pluginPkg>.boot.PluginContextHolder.getOrNull()}；未打包场景回退 {@link #activeContextOrNull()}。
     *
     * @return 当前插件上下文或 {@code null}
     */
    @Nullable
    public static PluginContext callerContextOrNull() {
        return activeContextOrNull();
    }

    /**
     * 获取当前生效的 {@link PluginContext}，未绑定时返回 {@code null}。
     *
     * @return 当前线程绑定的插件上下文或 {@code null}
     */
    @Nullable
    public static PluginContext activeContextOrNull() {
        return ScopedContext.currentOrNull();
    }

    /**
     * 返回当前所有存活（未关闭）的插件上下文只读快照（包含普通插件与轻插件）。
     *
     * @return 不可变存活插件上下文列表
     */
    @NotNull
    public static List<PluginContext> activeContexts() {
        List<PluginContext> result = new ArrayList<>();
        synchronized (LOADER_CONTEXT_LOCK) {
            for (AtomicReference<PluginContext> slot : LOADER_CONTEXTS.values()) {
                PluginContext ctx = slot.get();
                if (ctx != null && !ctx.isClosed() && !result.contains(ctx)) {
                    result.add(ctx);
                }
            }
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * 获取当前生效的 PluginContext：单轨 6.5/7.0 严禁静默回退，无上下文绑定时立即 Fail-Fast 抛出 {@link MissingPluginContextException}。
     *
     * @return 当前线程绑定的插件上下文（非 {@code null}）
     */
    @NotNull
    public static PluginContext activeContext() {
        PluginContext ctx = activeContextOrNull();
        if (ctx == null) {
            throw new MissingPluginContextException("TabooLib.activeContext()");
        }
        return ctx;
    }

    /**
     * 在当前生效上下文中推进并执行指定生命周期阶段的全部任务。
     *
     * @param lifeCycle 目标生命周期阶段
     */
    public static void lifeCycle(LifeCycle lifeCycle) {
        lifeCycle(lifeCycle, activeContext());
    }

    /**
     * 在指定插件上下文中推进并执行指定生命周期阶段的全部任务。
     *
     * @param lifeCycle 目标生命周期阶段
     * @param ctx       目标插件上下文
     */
    public static void lifeCycle(LifeCycle lifeCycle, PluginContext ctx) {
        if (ctx.isStopped()) {
            return;
        }
        long time = execution(() -> ScopedContext.runWith(ctx, () -> {
            // 记录生命周期
            if (lifeCycle != LifeCycle.RELOAD) {
                ctx.setCurrentLifeCycle(lifeCycle);
            }
            // 运行生命周期任务
            List<LifeCycleTask> taskList = ctx.drainLifeCycleTasks(lifeCycle);
            for (LifeCycleTask task : taskList) {
                task.run();
            }
        }));
        debug("生命周期 \"{0}\" ({1}) 用时 {2} 毫秒。", lifeCycle, ctx.getPluginId(), time);
    }

    /**
     * 推迟任务到指定生命周期下执行，如果生命周期已经过去则立即执行。
     *
     * @param lifeCycle 生命周期
     * @param priority  优先级（数值越小越先执行）
     * @param runnable  待执行任务
     */
    public static void registerLifeCycleTask(LifeCycle lifeCycle, int priority, Runnable runnable) {
        registerLifeCycleTask(lifeCycle, priority, runnable, activeContext());
    }

    /**
     * 推迟任务到指定插件上下文的生命周期下执行。
     *
     * @param lifeCycle 生命周期
     * @param priority  优先级（数值越小越先执行）
     * @param runnable  待执行任务
     * @param ctx       目标插件上下文
     */
    public static void registerLifeCycleTask(LifeCycle lifeCycle, int priority, Runnable runnable, PluginContext ctx) {
        ctx.registerLifeCycleTask(lifeCycle, priority, runnable);
    }

    /**
     * 获取当前生命周期。
     *
     * @return 当前上下文已推进到的生命周期阶段
     */
    @NotNull
    public static LifeCycle getCurrentLifeCycle() {
        return getCurrentLifeCycle(activeContext());
    }

    /**
     * 获取指定插件上下文当前已推进到的生命周期阶段。
     *
     * @param ctx 目标插件上下文
     * @return 生命周期阶段
     */
    @NotNull
    public static LifeCycle getCurrentLifeCycle(PluginContext ctx) {
        return ctx.getCurrentLifeCycle();
    }

    /**
     * 是否停止当前插件的 TabooLib 及插件加载流程。
     *
     * @return 已停止返回 {@code true}
     */
    public static boolean isStopped() {
        return isStopped(activeContext());
    }

    /**
     * 判断指定插件上下文的加载与生命周期流程是否已停止。
     *
     * @param ctx 目标插件上下文
     * @return 已停止返回 {@code true}
     */
    public static boolean isStopped(PluginContext ctx) {
        return ctx.isStopped();
    }

    /**
     * 停止或恢复当前插件的 TabooLib 及插件加载流程。
     *
     * @param value 是否停止
     */
    public static void setStopped(boolean value) {
        setStopped(value, activeContext());
    }

    /**
     * 停止或恢复指定插件上下文的 TabooLib 及插件加载流程。
     *
     * @param value 是否停止
     * @param ctx   目标插件上下文
     */
    public static void setStopped(boolean value, PluginContext ctx) {
        ctx.setStopped(value);
    }

    /** 单插件被唤醒类映射在 {@link PluginContext} 中的作用域键。 */
    private static final ContextKey<ConcurrentHashMap<String, Object>> AWOKEN_CLASSES_KEY = ContextKey.of("TabooLib.awakenedClasses");

    /** 单插件隔离 {@link ClassFinder} 在 {@link PluginContext} 中的作用域键。 */
    private static final ContextKey<ClassFinder> CLASS_FINDER_KEY = ContextKey.of("TabooLib.classFinder");

    /**
     * 获取当前插件所有被唤醒的类映射。
     *
     * @return 类名到实例的并发映射
     */
    public static Map<String, Object> getAwakenedClasses() {
        return getAwakenedClasses(activeContext());
    }

    /**
     * 获取指定插件上下文中所有被唤醒的类映射。
     *
     * @param ctx 目标插件上下文
     * @return 类名到实例的并发映射
     */
    public static Map<String, Object> getAwakenedClasses(PluginContext ctx) {
        return ctx.getOrPut(AWOKEN_CLASSES_KEY, ConcurrentHashMap::new);
    }

    /**
     * 获取类（默认初始化）。
     * 由于 Paper 1.20.6+ 会在运行时修改字节码以接管插件的 {@code Class.forName} 调用，
     * 因此 TabooLib 的外部模块均需要通过此方法获取类，以借助 Paper 的重定向机制。
     *
     * @param name 全限定类名
     * @return 加载得到的类对象
     * @throws ClassNotFoundException 类不存在时抛出
     */
    public static Class<?> getClass(String name) throws ClassNotFoundException {
        return getClass(name, activeContextOrNull());
    }

    /**
     * 使用指定插件上下文的 {@link ClassFinder} 加载并初始化类。
     *
     * @param name 全限定类名
     * @param ctx  目标插件上下文（可为 {@code null}，回退全局默认查找器）
     * @return 加载得到的类对象
     * @throws ClassNotFoundException 类不存在时抛出
     */
    public static Class<?> getClass(String name, PluginContext ctx) throws ClassNotFoundException {
        return getClassFinder(ctx).getClass(name);
    }

    /**
     * 使用当前上下文的 {@link ClassFinder} 加载类并控制是否执行静态初始化。
     *
     * @param name       全限定类名
     * @param initialize 是否初始化类
     * @return 加载得到的类对象
     * @throws ClassNotFoundException 类不存在时抛出
     */
    public static Class<?> getClass(String name, boolean initialize) throws ClassNotFoundException {
        return getClass(name, initialize, activeContextOrNull());
    }

    /**
     * 使用指定插件上下文的 {@link ClassFinder} 加载类并控制是否执行静态初始化。
     *
     * @param name       全限定类名
     * @param initialize 是否初始化类
     * @param ctx        目标插件上下文（可为 {@code null}）
     * @return 加载得到的类对象
     * @throws ClassNotFoundException 类不存在时抛出
     */
    public static Class<?> getClass(String name, boolean initialize, PluginContext ctx) throws ClassNotFoundException {
        return getClassFinder(ctx).getClass(name, initialize);
    }

    /**
     * 使用指定类加载器经当前上下文 {@link ClassFinder} 加载类。
     *
     * @param name        全限定类名
     * @param initialize  是否初始化类
     * @param classLoader 指定类加载器
     * @return 加载得到的类对象
     * @throws ClassNotFoundException 类不存在时抛出
     */
    public static Class<?> getClass(String name, boolean initialize, ClassLoader classLoader) throws ClassNotFoundException {
        return getClass(name, initialize, classLoader, activeContextOrNull());
    }

    /**
     * 使用指定类加载器经目标插件上下文的 {@link ClassFinder} 加载类。
     *
     * @param name        全限定类名
     * @param initialize  是否初始化类
     * @param classLoader 指定类加载器
     * @param ctx         目标插件上下文（可为 {@code null}）
     * @return 加载得到的类对象
     * @throws ClassNotFoundException 类不存在时抛出
     */
    public static Class<?> getClass(String name, boolean initialize, ClassLoader classLoader, PluginContext ctx) throws ClassNotFoundException {
        return getClassFinder(ctx).getClass(name, initialize, classLoader);
    }

    /**
     * 设置全局默认 {@link ClassFinder}（供未绑定单插件查找器时回退使用）。
     *
     * @param classFinder 全局默认类查找器
     * @deprecated 共享核模式下禁止全局覆盖类查找器，请改用 {@link #setClassFinder(ClassFinder, PluginContext)}。
     */
    @Deprecated
    public static void setClassFinder(ClassFinder classFinder) {
        TabooLib.classFinder = classFinder;
    }

    /**
     * 为指定插件上下文绑定隔离的 {@link ClassFinder}（随 {@code ctx.close()} 自动清理，绝不污染 L2 全局静态槽）。
     *
     * @param finder 单插件类查找器（传入 {@code null} 时移除覆盖并回退默认查找器）
     * @param ctx    目标插件上下文（不可为 {@code null}）
     */
    public static void setClassFinder(ClassFinder finder, PluginContext ctx) {
        if (ctx == null) {
            throw new MissingPluginContextException("TabooLib.setClassFinder");
        }
        if (finder == null) {
            ctx.remove(CLASS_FINDER_KEY);
        } else {
            ctx.put(CLASS_FINDER_KEY, finder);
        }
    }

    /**
     * 获取当前生效上下文对应的 {@link ClassFinder}（未覆盖时返回全局默认查找器）。
     *
     * @return 生效的类查找器
     */
    public static ClassFinder getClassFinder() {
        return getClassFinder(activeContextOrNull());
    }

    /**
     * 获取指定插件上下文对应的 {@link ClassFinder}（优先读取单插件隔离绑定，未绑定时回退全局默认查找器）。
     *
     * @param ctx 目标插件上下文（可为 {@code null}）
     * @return 生效的类查找器
     */
    public static ClassFinder getClassFinder(PluginContext ctx) {
        if (ctx != null) {
            ClassFinder scoped = ctx.get(CLASS_FINDER_KEY);
            if (scoped != null) {
                return scoped;
            }
        }
        return classFinder;
    }

    /**
     * 平台可扩展的类查找抽象，用于统一承载 {@code Class.forName} 委托与 Paper 重映射适配。
     */
    public static abstract class ClassFinder {

        /** 供子类实现调用的受保护默认构造器。 */
        protected ClassFinder() {
        }

        /**
         * 加载并初始化指定全限定类名的类。
         *
         * @param name 全限定类名
         * @return 类对象
         * @throws ClassNotFoundException 类不存在时抛出
         */
        public abstract Class<?> getClass(String name) throws ClassNotFoundException;

        /**
         * 加载指定全限定类名的类并控制是否执行静态初始化。
         *
         * @param name       全限定类名
         * @param initialize 是否初始化类
         * @return 类对象
         * @throws ClassNotFoundException 类不存在时抛出
         */
        public abstract Class<?> getClass(String name, boolean initialize) throws ClassNotFoundException;

        /**
         * 在指定类加载器上加载类。
         *
         * @param name        全限定类名
         * @param initialize  是否初始化类
         * @param classLoader 目标类加载器
         * @return 类对象
         * @throws ClassNotFoundException 类不存在时抛出
         */
        public abstract Class<?> getClass(String name, boolean initialize, ClassLoader classLoader) throws ClassNotFoundException;
    }

    /** 底层引导与无平台上下文阶段使用的 JDK 标准日志器。 */
    private static final Logger LOGGER = Logger.getLogger("TabooLib");

    /** 当前 JVM 默认语言环境是否为中文（用于 {@link #t(String, String)} 选词）。 */
    private static final boolean CHINESE_ENV = detectChineseEnvironment();

    /**
     * 检测当前 JVM 默认 {@link Locale} 是否以中文语言标签（{@code zh}）开头；异常时默认返回 {@code true}。
     *
     * @return 为中文环境时返回 {@code true}
     */
    private static boolean detectChineseEnvironment() {
        try {
            return Locale.getDefault().toLanguageTag().startsWith("zh");
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * 仅在开启调试模式（{@link Environment#isDebugMode()}）时以 {@code [DEBUG]} 前缀输出格式化日志。
     *
     * @param message 日志消息模板（支持 {@link MessageFormat} 占位符）
     * @param args    格式化参数
     */
    public static void debug(Object message, Object... args) {
        if (Environment.isDebugMode()) {
            LOGGER.log(Level.INFO, "[DEBUG] " + format(message, args));
        }
    }

    /**
     * 以 {@link Level#INFO} 级别输出格式化日志。
     *
     * @param message 日志消息模板
     * @param args    格式化参数
     */
    public static void println(Object message, Object... args) {
        LOGGER.log(Level.INFO, format(message, args));
    }

    /**
     * 以 {@link Level#WARNING} 级别输出格式化警告日志。
     *
     * @param message 日志消息模板
     * @param args    格式化参数
     */
    public static void warning(Object message, Object... args) {
        LOGGER.log(Level.WARNING, format(message, args));
    }

    /**
     * 以 {@link Level#WARNING} 级别输出带异常堆栈的格式化警告日志。
     *
     * @param cause   关联异常
     * @param message 日志消息模板
     * @param args    格式化参数
     */
    public static void warning(Throwable cause, Object message, Object... args) {
        LOGGER.log(Level.WARNING, format(message, args), cause);
    }

    /**
     * 以 {@link Level#SEVERE} 级别输出格式化错误日志。
     *
     * @param message 日志消息模板
     * @param args    格式化参数
     */
    public static void error(Object message, Object... args) {
        LOGGER.log(Level.SEVERE, format(message, args));
    }

    /**
     * 判断当前运行环境是否被识别为中文语言环境。
     *
     * @return 中文环境返回 {@code true}
     */
    public static boolean isChineseEnvironment() {
        return CHINESE_ENV;
    }

    /**
     * 按当前语言环境在中文与英文文本之间择一返回。
     *
     * @param zh 中文文案
     * @param en 英文文案
     * @return 当前语言环境对应的文案
     */
    public static String t(String zh, String en) {
        return CHINESE_ENV ? zh : en;
    }

    /**
     * 使用 {@link MessageFormat} 格式化日志文本；无参数时直接调用 {@link Objects#toString(Object)}。
     *
     * @param message 消息模板对象
     * @param args    占位符参数
     * @return 格式化后的文本
     */
    private static String format(Object message, Object... args) {
        if (args == null || args.length == 0) {
            return Objects.toString(message);
        }
        return MessageFormat.format(Objects.toString(message), args);
    }

    /**
     * 执行给定的代码块，并返回所用时间（以毫秒为单位）。
     *
     * @param task 要执行的代码块
     * @return 执行代码块所用的时间（以毫秒为单位）
     */
    public static long execution(Runnable task) {
        long startTime = System.nanoTime();
        task.run();
        long endTime = System.nanoTime();
        return (endTime - startTime) / 1_000_000;
    }
}

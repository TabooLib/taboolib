package taboolib.common.runtime;

import taboolib.common.TabooLib;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 一次插件加载持有的数据与清理动作。
 *
 * 写入、资源挂载、开始关闭共用同一把锁。读取槽位不加锁，插件工厂和清理回调在锁外执行。
 * 卸载先封闭写入，再逆序释放资源，最后清空数据，确保清理回调仍能访问已有值。
 */
final class ContextScope {

    /** 诊断只需要插件名，无需反向引用 PluginContext。 */
    private final String pluginId;

    /** 基于 ContextKey 对象身份索引的单插件类型安全作用域数据表。 */
    private final Map<ContextKey<?>, Object> values = new ConcurrentHashMap<>();

    /** 串行执行单例工厂，同时检测递归初始化。此锁独立于关闭流程。 */
    private final Set<ContextKey<?>> initializing = new HashSet<>();

    /** 以注册身份为键，相同回调可独立注册和摘除。由 LinkedHashMap 维护顺序。 */
    private final Map<Registration, AutoCloseable> callbacks = new LinkedHashMap<>();

    /** 插件级单例清理的去重键，关闭时一并释放。 */
    private final Set<Object> onceKeys = new HashSet<>();

    /** 首次达到 512 个活跃回调时告警，后续水位按 4 倍退避。 */
    private int nextThreshold = 512;

    /** 报告在开始关闭时发布，同时作为唯一的关闭标记。 */
    private volatile CloseReport report;

    ContextScope(String pluginId) {
        this.pluginId = pluginId;
    }

    /** 未开始关闭时返回 null。 */
    CloseReport report() {
        return report;
    }

    /** 所有写入共用这一检查，拒绝异步任务在卸载后重新持有插件对象。 */
    void requireOpen() {
        if (report != null) {
            throw new IllegalStateException("PluginContext is closing or closed: " + pluginId);
        }
    }

    // 作用域数据

    /** 类型转换只发生在槽位边界。 */
    @SuppressWarnings("unchecked")
    <T> T get(ContextKey<T> key) {
        return (T) values.get(key);
    }

    /** 覆盖现有值，返回旧值。 */
    @SuppressWarnings("unchecked")
    synchronized <T> T put(ContextKey<T> key, T value) {
        requireOpen();
        return (T) values.put(key, value);
    }

    /** 竞争失败时返回已经存在的值。 */
    @SuppressWarnings("unchecked")
    synchronized <T> T putIfAbsent(ContextKey<T> key, T value) {
        requireOpen();
        return (T) values.putIfAbsent(key, value);
    }

    /** 卸载回调仍可主动移除已有值。 */
    @SuppressWarnings("unchecked")
    <T> T remove(ContextKey<T> key) {
        return (T) values.remove(key);
    }

    /** 普通值允许多个工厂并发执行，只有第一个成功写入的值生效。 */
    <T> T getOrPut(ContextKey<T> key, Supplier<? extends T> factory) {
        T existing = get(key);
        if (existing != null) {
            return existing;
        }

        // 在桶锁外执行工厂方法，避免嵌套 getOrPut(otherKey) 触发 ConcurrentHashMap Recursive update。
        requireOpen();
        T created = Objects.requireNonNull(factory.get(), () -> "ContextKey supplier returned null for: " + key);
        T previous = putIfAbsent(key, created);
        return previous != null ? previous : created;
    }

    /** 普通单例随作用域释放引用，即使它实现了 AutoCloseable 也不会主动关闭。 */
    <T> T getOrCreateOnce(ContextKey<T> key, Supplier<? extends T> factory) {
        return getOrCreate(key, factory, this::publishValue);
    }

    /** 托管单例发布时同步挂载清理动作。 */
    <T extends AutoCloseable> T getOrCreateResource(ContextKey<T> key, Supplier<? extends T> factory) {
        return getOrCreate(key, factory, this::publishResource);
    }

    /** 缓存命中直接返回。未命中时串行创建，允许工厂嵌套初始化其他键。 */
    private <T> T getOrCreate(ContextKey<T> key, Supplier<? extends T> factory, BiFunction<ContextKey<T>, T, T> publish) {
        requireOpen();
        T cached = get(key);
        if (cached != null) {
            return cached;
        }

        synchronized (initializing) {
            requireOpen();
            T existing = get(key);
            if (existing != null) {
                return existing;
            }
            if (!initializing.add(key)) {
                throw new IllegalStateException("Recursive initialization: " + key);
            }
            try {
                T created = Objects.requireNonNull(factory.get(), "factory returned null");
                return publish.apply(key, created);
            } finally {
                initializing.remove(key);
            }
        }
    }

    /** 普通单例在创建期间遇到卸载时只记录迟到，不接管对象的关闭责任。 */
    private synchronized <T> T publishValue(ContextKey<T> key, T created) {
        if (report != null) {
            report.recordLate();
        }
        T existing = putIfAbsent(key, created);
        return existing != null ? existing : created;
    }

    /** 工厂运行期间可能已有其他写入者占用槽位。仅释放未被采用的实例。 */
    private <T extends AutoCloseable> T publishResource(ContextKey<T> key, T created) {
        T existing;
        Registration registration = null;
        synchronized (this) {
            existing = get(key);
            if (report == null && existing == null) {
                registration = attach(created);
                values.put(key, created);
            }
        }

        if (registration != null) {
            warnIfNeeded(registration, created);
            return created;
        }
        if (created != existing) {
            discard(created);
        }
        requireOpen();
        return existing;
    }

    // 资源托管

    /** 空资源与关闭后迟到的注册都没有可摘除的节点。 */
    private static final AutoCloseable NOOP = () -> {};

    /** 注册可提前摘除的回调。调用方始终可以安全关闭返回的句柄。 */
    AutoCloseable register(AutoCloseable action) {
        Registration handle = register(null, action);
        return handle != null ? handle : NOOP;
    }

    /** 同一个键只挂载一次。重复提交的回调不参与清理。 */
    boolean registerOnce(Object key, AutoCloseable action) {
        return register(Objects.requireNonNull(key, "key"), action) != null;
    }

    /** 普通注册与按键去重共用同一关闭边界。只有成功挂载才返回句柄。 */
    private Registration register(Object key, AutoCloseable action) {
        if (action == null) {
            return null;
        }

        Registration handle = null;
        synchronized (this) {
            if (report == null) {
                if (key != null && !onceKeys.add(key)) {
                    return null;
                }
                handle = attach(action);
            }
        }

        if (handle == null) {
            discard(action);
        } else {
            warnIfNeeded(handle, action);
        }
        return handle;
    }

    /** 所有资源共用的挂载点。锁内只记录水位，避免在写入锁内采集堆栈或调用日志系统。 */
    private Registration attach(AutoCloseable action) {
        assert Thread.holdsLock(this);
        Registration handle = new Registration(this);
        callbacks.put(handle, action);
        if (callbacks.size() >= nextThreshold) {
            handle.warningCount = callbacks.size();
            nextThreshold = nextThreshold <= Integer.MAX_VALUE / 4 ? nextThreshold * 4 : Integer.MAX_VALUE;
        }
        return handle;
    }

    /** 卸载期间迟到的资源立即释放。正常运行时发生创建冲突，释放失败则向调用方报告。 */
    private void discard(AutoCloseable action) {
        if (report != null) {
            report.recordLate();
        }
        release(action);
    }

    /** 单项清理失败记入卸载报告，继续释放其余资源。 */
    private void release(AutoCloseable action) {
        try {
            action.close();
        } catch (Throwable failure) {
            if (report == null) {
                throw new IllegalStateException("Failed to discard duplicate resource", failure);
            }
            report.recordFailure(action, failure);
        }
    }

    /**
     * 首次关闭返回待完成的报告，重复关闭返回 null。
     * 先封闭写入，再在锁外逆序清理，所有回调执行完毕后才释放剩余的作用域引用。
     */
    CloseReport close(ClassLoader loader) {
        List<AutoCloseable> pending = beginClose(loader);
        if (pending == null) {
            return null;
        }

        Collections.reverse(pending);
        pending.forEach(this::release);
        values.clear();
        return report;
    }

    /** 关闭快照只生成一次。先断开所有句柄，防止重入注销改变已经确定的清理顺序。 */
    private synchronized List<AutoCloseable> beginClose(ClassLoader loader) {
        if (report != null) {
            return null;
        }
        report = new CloseReport(pluginId, loader, callbacks.size());
        List<AutoCloseable> pending = new ArrayList<>(callbacks.values());
        callbacks.keySet().forEach(handle -> handle.owner = null);
        callbacks.clear();
        onceKeys.clear();
        return pending;
    }

    /**
     * 可在插件关闭前以 O(1) 摘除的句柄。句柄本身不保存业务回调，
     * 摘除后也不会继续引用表内其他资源。
     */
    private static final class Registration implements AutoCloseable {

        private volatile ContextScope owner;

        /** 仅触发告警的注册记录携带当时的活跃数量。 */
        private int warningCount;

        private Registration(ContextScope owner) {
            this.owner = owner;
        }

        /** 只取消本次注册，不执行原始清理动作。重复关闭安全。 */
        @Override
        public void close() {
            ContextScope scope = owner;
            if (scope == null) {
                return;
            }
            synchronized (scope) {
                scope.callbacks.remove(this);
                owner = null;
            }
        }
    }

    // 资源诊断

    /** 读计数无需遍历回调表。 */
    synchronized int closeableCount() {
        return callbacks.size();
    }

    /** 仅复制回调类型和数量，不向诊断查询暴露业务对象。 */
    Map<String, Integer> topCloseableSources(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be positive");
        }

        Map<String, Integer> counts = new HashMap<>();
        synchronized (this) {
            for (AutoCloseable action : callbacks.values()) {
                counts.merge(action.getClass().getName(), 1, Integer::sum);
            }
        }

        // 排序放在锁外，避免诊断命令长时间阻塞注册和卸载。
        Map<String, Integer> result = new LinkedHashMap<>();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(limit)
                .forEachOrdered(entry -> result.put(entry.getKey(), entry.getValue()));
        return result;
    }

    /** 触发水位线的调用未必是主要来源，分别报告触发位置和占用最多的回调类型。 */
    private void warnIfNeeded(Registration handle, AutoCloseable sample) {
        if (handle.warningCount == 0) {
            return;
        }
        TabooLib.warning(
                "PluginContext ''{0}'' closeableCount reached {1,number,#} (threshold sample={2}, caller={3}, top active callbacks={4}). "
                        + "Detach short-lived handles returned by registerCloseable(...) on completion, "
                        + "or use registerCloseableOnce(key, closeable) for plugin-lifetime cleanup.",
                pluginId,
                handle.warningCount,
                sample.getClass().getName(),
                captureCallerSummary(),
                topCloseableSources(5)
        );
    }

    /** 水位告警时才采样调用位置，跳过内部作用域与上下文入口。 */
    private static String captureCallerSummary() {
        return Arrays.stream(new Throwable().getStackTrace())
                .filter(frame -> !frame.getClassName().equals(ContextScope.class.getName()))
                .filter(frame -> !frame.getClassName().equals(PluginContext.class.getName()))
                .limit(3)
                .map(StackTraceElement::toString)
                .collect(Collectors.joining(" <- "));
    }
}

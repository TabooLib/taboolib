package taboolib.common.runtime.kernel;

import taboolib.common.TabooLib;
import taboolib.common.runtime.PluginContext;
import taboolib.common.runtime.ScopedContext;

import java.util.*;

/**
 * 共享核全服级（KERNEL）钩子协调器与宿主交接（Host Handoff）：
 * <ul>
 *   <li>活跃插件数从 {@code 0 -> 1} 时挂载一次，从 {@code 1 -> 0} 时卸载；
 *       若当前承载全服级平台资源（如全服 Netty {@code MeteorInjector}）的宿主插件被卸载且仍有其他存活插件，
 *       自动触发 {@link KernelHostHandler#onHostHandoff(PluginContext, PluginContext)} 将宿主平滑迁移至下一存活插件。</li>
 * </ul>
 */
public final class KernelHooks {

    /**
     * 保护活跃插件列表、处理器注册表及当前宿主的互斥锁。
     */
    private static final Object LOCK = new Object();

    /**
     * 按启用顺序维护的当前活跃根插件上下文列表。
     */
    private static final List<PluginContext> ACTIVE_PLUGINS = new ArrayList<>();

    /**
     * 按注册顺序维护的已注册全服宿主处理器映射（处理器 ID → 实例）。
     */
    private static final Map<String, KernelHostHandler> KERNEL_HANDLERS = new LinkedHashMap<>();

    /**
     * 当前承载全服级平台资源的宿主插件上下文（无活跃插件时为 {@code null}）。
     */
    private static volatile PluginContext currentHost;

    /**
     * 是否已通过 {@link ServiceLoader} 加载过共享核内置 SPI 处理器。
     */
    private static volatile boolean spiHandlersLoaded = false;

    /**
     * 工具类禁止实例化。
     */
    private KernelHooks() {
    }

    /**
     * 通过 {@link ServiceLoader} 发现共享核内置的 {@link KernelHostHandler} 扩展（例如 {@code common-light-plugin}），
     * 避免微内核与上层核心模块产生双向依赖。
     */
    private static void ensureSpiHandlersLoaded() {
        if (spiHandlersLoaded) {
            return;
        }
        List<KernelHostHandler> discovered = new ArrayList<>();
        synchronized (LOCK) {
            if (spiHandlersLoaded) {
                return;
            }
            spiHandlersLoaded = true;
            try {
                for (KernelHostHandler handler : ServiceLoader.load(KernelHostHandler.class, KernelHooks.class.getClassLoader())) {
                    if (handler != null && !KERNEL_HANDLERS.containsKey(handler.id())) {
                        KERNEL_HANDLERS.put(handler.id(), handler);
                        discovered.add(handler);
                    }
                }
            } catch (Throwable ex) {
                TabooLib.warning(ex, TabooLib.t("加载共享核 SPI 钩子失败", "Failed to load KernelHostHandler SPI providers"));
            }
        }
        PluginContext host = currentHost;
        if (host != null && !discovered.isEmpty()) {
            for (KernelHostHandler handler : discovered) {
                try {
                    ScopedContext.runWith(host, () -> handler.onKernelStart(host));
                } catch (Throwable ex) {
                    logFailure(handler, "onKernelStart", ex);
                }
            }
        }
    }

    /**
     * 注册全服级（KERNEL）宿主托管处理器。若当前已有活跃插件，立即以当前宿主启动。
     *
     * @param handler 待注册的全服宿主处理器（非 {@code null}）
     */
    public static void registerKernelHandler(KernelHostHandler handler) {
        Objects.requireNonNull(handler, "handler");
        PluginContext hostToStart = null;
        synchronized (LOCK) {
            if (KERNEL_HANDLERS.containsKey(handler.id())) {
                return;
            }
            KERNEL_HANDLERS.put(handler.id(), handler);
            if (currentHost != null) {
                hostToStart = currentHost;
            }
        }
        if (hostToStart != null) {
            PluginContext host = hostToStart;
            ScopedContext.runWith(host, () -> handler.onKernelStart(host));
        }
    }

    /**
     * 插件启用时调用（平台侧插件此时已处于启用状态，可安全承载全服资源）：
     * 若为首个活跃插件（0 -> 1），推举为宿主并启动所有 KERNEL 处理器。
     * <p>
     * 不可在 CONST 阶段调用：Bukkit 先加载全部插件再按各自 load 阶段启用，加载顺序不等于启用顺序，
     * 过早挂载会把尚未启用的插件推举为宿主。
     *
     * @param ctx 已启用的插件上下文（非 {@code null}）
     */
    public static void onPluginAttach(PluginContext ctx) {
        Objects.requireNonNull(ctx, "ctx");
        ensureSpiHandlersLoaded();
        List<KernelHostHandler> toStart = null;
        synchronized (LOCK) {
            if (!ACTIVE_PLUGINS.contains(ctx)) {
                ACTIVE_PLUGINS.add(ctx);
            }
            if (currentHost == null) {
                currentHost = ctx;
                toStart = new ArrayList<>(KERNEL_HANDLERS.values());
            }
        }
        if (toStart != null) {
            for (KernelHostHandler handler : toStart) {
                try {
                    ScopedContext.runWith(ctx, () -> handler.onKernelStart(ctx));
                } catch (Throwable ex) {
                    logFailure(handler, "onKernelStart", ex);
                }
            }
        }
    }

    /**
     * 根插件进入 {@code DISABLE} 前调用，通知全服宿主处理器先卸载依赖该原生插件的子资源（如原生轻插件）。
     *
     * @param ctx 即将停用的插件上下文（为 {@code null} 时忽略）
     */
    public static void onPluginDisabling(PluginContext ctx) {
        if (ctx == null) {
            return;
        }
        List<KernelHostHandler> handlers;
        PluginContext scope;
        synchronized (LOCK) {
            if (KERNEL_HANDLERS.isEmpty()) {
                return;
            }
            handlers = new ArrayList<>(KERNEL_HANDLERS.values());
            scope = currentHost != null ? currentHost : ctx;
        }
        for (int i = handlers.size() - 1; i >= 0; i--) {
            KernelHostHandler handler = handlers.get(i);
            try {
                ScopedContext.runWith(scope, () -> handler.onPluginDisabling(ctx));
            } catch (Throwable ex) {
                logFailure(handler, "onPluginDisabling", ex);
            }
        }
    }

    /**
     * 插件卸载时调用：
     * - 若卸载的是当前 KERNEL 宿主且仍有其他存活插件，触发宿主交接（Host Handoff）；
     * - 若最后一个存活插件卸载（1 -> 0），触发全部 KERNEL 处理器停机清理；
     * - 若卸载的是非宿主原生插件，触发 {@link KernelHostHandler#onPluginDetach(PluginContext)} 清理依赖该插件的资源。
     *
     * @param ctx 正在卸载的插件上下文（为 {@code null} 时忽略）
     */
    public static void onPluginDetach(PluginContext ctx) {
        if (ctx == null) {
            return;
        }
        PluginContext nextHost = null;
        PluginContext hostSnapshot = null;
        boolean wasHost = false;
        boolean stopAll = false;
        List<KernelHostHandler> handlers = Collections.emptyList();
        synchronized (LOCK) {
            ACTIVE_PLUGINS.remove(ctx);
            if (!KERNEL_HANDLERS.isEmpty()) {
                handlers = new ArrayList<>(KERNEL_HANDLERS.values());
            }
            if (currentHost == ctx) {
                wasHost = true;
                if (ACTIVE_PLUGINS.isEmpty()) {
                    currentHost = null;
                    stopAll = true;
                } else {
                    nextHost = ACTIVE_PLUGINS.get(0);
                    currentHost = nextHost;
                }
            } else {
                hostSnapshot = currentHost;
            }
        }
        if (!wasHost) {
            if (hostSnapshot != null && !handlers.isEmpty()) {
                PluginContext scope = hostSnapshot;
                for (int i = handlers.size() - 1; i >= 0; i--) {
                    KernelHostHandler handler = handlers.get(i);
                    try {
                        ScopedContext.runWith(scope, () -> handler.onPluginDetach(ctx));
                    } catch (Throwable ex) {
                        logFailure(handler, "onPluginDetach", ex);
                    }
                }
            }
            return;
        }
        if (stopAll) {
            for (int i = handlers.size() - 1; i >= 0; i--) {
                KernelHostHandler handler = handlers.get(i);
                try {
                    ScopedContext.runWith(ctx, () -> handler.onKernelStop(ctx));
                } catch (Throwable ex) {
                    logFailure(handler, "onKernelStop", ex);
                }
            }
        } else if (nextHost != null) {
            PluginContext newHost = nextHost;
            for (KernelHostHandler handler : handlers) {
                try {
                    ScopedContext.runWith(newHost, () -> handler.onHostHandoff(ctx, newHost));
                } catch (Throwable ex) {
                    logFailure(handler, "onHostHandoff", ex);
                }
            }
        }
    }

    /**
     * 单个处理器失败不阻断其余处理器与插件挂载/卸载，但必须留下带堆栈的日志，否则全服资源失效将无从排查。
     *
     * @param handler 发生异常的处理器
     * @param phase   生命周期回调阶段名（如 {@code onKernelStart}）
     * @param ex      捕获的异常
     */
    private static void logFailure(KernelHostHandler handler, String phase, Throwable ex) {
        TabooLib.warning(ex, TabooLib.t("共享核钩子 {0} 执行 {1} 失败", "Kernel hook {0} failed in {1}"), handler.id(), phase);
    }

    /**
     * 获取当前承载全服级资源的宿主插件上下文；无活跃插件时返回 {@code null}。
     *
     * @return 当前宿主上下文或 {@code null}
     */
    public static PluginContext getCurrentHost() {
        return currentHost;
    }

    /**
     * 返回当前存活并已挂载的根插件数量。
     *
     * @return 活跃插件计数
     */
    public static int activePluginCount() {
        synchronized (LOCK) {
            return ACTIVE_PLUGINS.size();
        }
    }

    /**
     * 返回当前活跃插件上下文的只读快照（按挂载顺序）。
     *
     * @return 不可变活跃插件上下文列表
     */
    public static List<PluginContext> getActivePlugins() {
        synchronized (LOCK) {
            return Collections.unmodifiableList(new ArrayList<>(ACTIVE_PLUGINS));
        }
    }

    /**
     * 仅供单测隔离清理使用。
     */
    public static void resetForTesting() {
        synchronized (LOCK) {
            ACTIVE_PLUGINS.clear();
            KERNEL_HANDLERS.clear();
            currentHost = null;
            spiHandlersLoaded = false;
        }
    }
}

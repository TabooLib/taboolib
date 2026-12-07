package taboolib.common.runtime;

import java.util.function.Supplier;

/**
 * 同步生命周期与回调传播使用的线程局部上下文栈。
 * <p>
 * 采用单槽 {@code ThreadLocal<Holder>} + 调用栈局部变量保存前驱（{@link #push}/{@link #pop}），
 * 裸线程读取 {@link #currentOrNull()} 零分配，高频事件与回调热路径零 {@code ArrayDeque}/{@code ThreadLocalMap.Entry} 分配；
 * 退出至栈空时立即将 {@code Holder.current} 置空，杜绝线程池线程对已卸载 {@link PluginContext} 的强引用残留。
 * <p>
 * 禁止在未显式传播上下文的脱栈线程中依赖本类；若当前线程未绑定上下文，
 * {@link #require(String)} 将立即抛出 {@link MissingPluginContextException}，绝不静默串用其他插件上下文。
 */
public final class ScopedContext {

    /**
     * 线程局部单槽容器，用于在栈空时仅清空 {@link #current} 引用而不反复增删 {@code ThreadLocalMap} 条目。
     */
    private static final class Holder {
        /** 当前线程栈顶绑定的插件上下文（无绑定时为 {@code null}）。 */
        PluginContext current;

        /** 创建空线程槽位容器。 */
        Holder() {
        }
    }

    /** 保存每条线程上下文单槽容器的 {@link ThreadLocal}。 */
    private static final ThreadLocal<Holder> CURRENT = new ThreadLocal<>();

    /** 工具类禁止实例化。 */
    private ScopedContext() {
    }

    /**
     * 获取当前线程栈顶的 {@link PluginContext}，未绑定时返回 {@code null}（裸线程零分配）。
     *
     * @return 当前绑定的插件上下文或 {@code null}
     */
    public static PluginContext currentOrNull() {
        Holder holder = CURRENT.get();
        return holder != null ? holder.current : null;
    }

    /**
     * 获取当前线程栈顶的 {@link PluginContext}；未绑定时快速失败并抛出 {@link MissingPluginContextException}。
     *
     * @param callSiteHint 调用点说明，用于异常提示定位脱栈来源
     * @return 当前绑定的插件上下文（非 {@code null}）
     */
    public static PluginContext require(String callSiteHint) {
        PluginContext ctx = currentOrNull();
        if (ctx == null) {
            throw new MissingPluginContextException(callSiteHint);
        }
        return ctx;
    }

    /**
     * 将指定 {@link PluginContext} 压入当前线程并返回先前的上下文（供无 lambda 分配的热路径配合 {@link #pop(PluginContext)} 使用）。
     *
     * @param ctx 目标插件上下文（不可为 {@code null}）
     * @return 压栈前线程绑定的上下文（可能为 {@code null}）
     */
    public static PluginContext push(PluginContext ctx) {
        if (ctx == null) {
            throw new IllegalArgumentException("PluginContext must not be null");
        }
        Holder holder = CURRENT.get();
        if (holder == null) {
            holder = new Holder();
            CURRENT.set(holder);
            holder.current = ctx;
            return null;
        }
        PluginContext prev = holder.current;
        holder.current = ctx;
        return prev;
    }

    /**
     * 恢复先前由 {@link #push(PluginContext)} 返回的上下文；当 {@code prev == null} 时清空强引用而不移除槽位，避免高频事件反复分配 {@code ThreadLocalMap.Entry}。
     *
     * @param prev 先前保存的上下文引用（可为 {@code null}）
     */
    public static void pop(PluginContext prev) {
        Holder holder = CURRENT.get();
        if (holder != null) {
            holder.current = prev;
        }
    }

    /**
     * 将指定 {@link PluginContext} 压入当前线程并执行任务，结束后保证还原先前上下文（栈空时清空引用）。
     *
     * @param ctx  目标插件上下文
     * @param task 待执行任务
     */
    public static void runWith(PluginContext ctx, Runnable task) {
        PluginContext prev = push(ctx);
        try {
            task.run();
        } finally {
            pop(prev);
        }
    }

    /**
     * 将指定 {@link PluginContext} 压入当前线程并执行带返回值的任务，结束后保证还原先前上下文（栈空时清空引用）。
     *
     * @param <T>  返回值类型
     * @param ctx  目标插件上下文
     * @param task 待执行任务
     * @return 任务返回值
     */
    public static <T> T callWith(PluginContext ctx, Supplier<T> task) {
        PluginContext prev = push(ctx);
        try {
            return task.get();
        } finally {
            pop(prev);
        }
    }
}

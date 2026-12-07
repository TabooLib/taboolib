package taboolib.common.runtime.platform;

import taboolib.common.LifeCycle;
import taboolib.common.runtime.PluginContext;

/**
 * 平台无关的单插件生命周期驱动会话（由共享核中的 {@link PlatformProvider} 实现，
 * 供各平台极薄入口壳的延迟链接私有桥与轻插件容器直接强类型调用，0 处 {@code Method.invoke}）。
 */
public interface PlatformSession extends AutoCloseable {

    /**
     * 获取当前会话绑定的插件上下文。
     *
     * @return 关联的 {@link PluginContext}
     */
    PluginContext getContext();

    /**
     * 推进当前插件至指定生命周期阶段（{@link LifeCycle#CONST} / {@link LifeCycle#INIT} /
     * {@link LifeCycle#LOAD} / {@link LifeCycle#ENABLE} / {@link LifeCycle#ACTIVE} / {@link LifeCycle#DISABLE}）。
     * 推进至 {@link LifeCycle#DISABLE} 时自动完成资源关闭。
     *
     * @param stage 目标生命周期阶段
     */
    void lifeCycle(LifeCycle stage);

    /**
     * 通过平台调度器（主线程 / Folia / 代理调度器）异步安排 {@link LifeCycle#ACTIVE} 阶段回调；
     * 默认实现立即同步推进 {@link LifeCycle#ACTIVE}。
     */
    default void scheduleActive() {
        lifeCycle(LifeCycle.ACTIVE);
    }

    /**
     * 平台可选扩展钩子（例如 Bukkit 的 {@code worldGenerator} / {@code biomeProvider}）。
     *
     * @param hookName 平台钩子名称
     * @param args     钩子调用参数
     * @return 钩子返回值，平台未实现时返回 {@code null}
     */
    default Object invokeHook(String hookName, Object... args) {
        return null;
    }

    /**
     * 分离内核钩子并关闭底层 {@link PluginContext}，释放全部单插件资源。
     */
    @Override
    void close();
}

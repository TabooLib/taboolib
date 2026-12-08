package taboolib.common.runtime.kernel;

import taboolib.common.runtime.PluginContext;

/**
 * 全服级共享资源宿主交接协议（例如 {@code ProtocolHandler} 的全服 Netty 主注入器）。
 */
public interface KernelHostHandler {

    /**
     * 返回本全服宿主处理器的唯一标识（用于注册去重与日志定位）。
     *
     * @return 处理器唯一 ID
     */
    String id();

    /**
     * 活跃插件数 0 -> 1 时首次启动，传入初始宿主插件上下文。
     *
     * @param hostContext 初始宿主插件上下文
     */
    void onKernelStart(PluginContext hostContext);

    /**
     * 当前宿主插件即将卸载且仍有存活插件时触发，将全服级平台句柄平稳迁移到 {@code newHost}。
     *
     * @param oldHost 即将卸载的原宿主上下文
     * @param newHost 接管全服资源的新宿主上下文
     */
    void onHostHandoff(PluginContext oldHost, PluginContext newHost);

    /**
     * 最后一个存活插件卸载（1 -> 0）时彻底释放全服级资源。
     *
     * @param lastHost 最后一个卸载的宿主上下文
     */
    void onKernelStop(PluginContext lastHost);

    /**
     * 某个根插件即将执行 {@code DISABLE} 生命周期时触发（在其自身 {@code onDisable} 之前），
     * 便于依赖该原生插件的轻插件先于其完成停用清理。
     *
     * @param plugin 即将停用的插件上下文
     */
    default void onPluginDisabling(PluginContext plugin) {
    }

    /**
     * 非当前宿主的根插件完成卸载分离时触发（覆盖未经过正常 {@code DISABLE} 直接关闭上下文的场景）。
     *
     * @param plugin 已卸载分离的插件上下文
     */
    default void onPluginDetach(PluginContext plugin) {
    }
}

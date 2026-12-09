package taboolib.common;

/**
 * 插件在 TabooLib 运行时中按序推进的生命周期阶段枚举。
 *
 * @author sky
 * @since 2021/6/28 10:28 下午
 */
public enum LifeCycle {

    /** 未启动初始状态。 */
    NONE,

    /**
     * 构造期最早的预初始化/扫描阶段（历史名称，现仅作兼容保留）。
     *
     * @deprecated 自 6.5.0 起，{@code CONST} 已不再对应入口壳静态代码块（{@code <clinit>} / {@code static {}}）时机，
     * 而是与 {@link #INIT} 在插件主类构造完成（{@code super()} 之后）的同一调用栈内连续顺序执行。原因如下：
     * <ul>
     *   <li>单轨微内核要求在启动阶段即绑定完整的 {@code PluginContext}（需非空平台插件实例、数据目录及平台注入参数，
     *       例如 Velocity 的构造器注入），静态初始化阶段无法获取这些平台对象；</li>
     *   <li>在 {@code static {}} 中执行启动引导会导致 {@code Class.forName} 等类加载操作意外触发引导，
     *       且异常会被包装为不可恢复的 {@link ExceptionInInitializerError}；</li>
     *   <li>轻插件由容器托管加载，不经过平台入口壳的静态初始化流程。</li>
     * </ul>
     * 当前运行期触发顺序保持不变（仍先于 {@link #INIT} 执行，以兼容既有 {@code @Awake} 默认值与内部扫描顺序）；
     * 新代码请优先使用 {@link #INIT}、{@link #LOAD}、{@link #ENABLE} 或 {@link #ACTIVE}。
     */
    @Deprecated
    CONST,

    /** 插件主类实例化与共享核基础初始化阶段。 */
    INIT,

    /** 平台插件加载（{@code onLoad}）阶段。 */
    LOAD,

    /** 平台插件启用（{@code onEnable}）阶段。 */
    ENABLE,

    /** 服务器完全启动（首个主线程调度 tick）阶段。 */
    ACTIVE,

    /** 平台插件卸载（{@code onDisable}）阶段。 */
    DISABLE,

    /** 插件热重载成功后，对本次重建并激活的新实例触发一次。 */
    RELOAD
}

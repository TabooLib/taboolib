package taboolib.common.dev

/**
 * 平台原生插件热重载 SPI。
 *
 * Bukkit、Bungee 等支持开发期常规插件热重载的平台通过
 * `META-INF/services/taboolib.common.dev.DevPluginReloader` 注册实现；
 * 不支持的平台（如 Velocity、AfyBroker）无需实现，命令路由会自动给出降级提示。
 */
interface DevPluginReloader {

    /**
     * 匹配的平台标识（与 `PlatformProvider.platformId()` 一致，如 `"bukkit"`、`"bungee"`）。
     *
     * @return 平台唯一标识（大小写不敏感）
     */
    fun platformId(): String

    /**
     * 返回当前服务端已加载的全部原生插件名称列表（用于命令补全）。
     *
     * @return 插件名称集合
     */
    fun listPluginNames(): List<String>

    /**
     * 对指定原生插件执行热重载。
     *
     * @param pluginName 目标插件名称
     * @param force      是否忽略下游硬依赖护栏强制重载
     * @return 热重载执行结果
     */
    fun reload(pluginName: String, force: Boolean): DevReloadOutcome
}

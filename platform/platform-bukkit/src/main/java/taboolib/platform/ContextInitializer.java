package taboolib.platform;

import taboolib.common.runtime.PluginContext;

/**
 * Bukkit 平台插件上下文预初始化扩展 SPI（通过 {@code META-INF/services/taboolib.platform.ContextInitializer} 注册）。
 * <p>
 * 在平台装配 {@link PluginContext} 并绑定静态上下文锚点之后、执行 CONST 类扫描之前按发现顺序调用，
 * 供可选模块（如 {@code bukkit-nms} 的 {@code .bin} 代理转译与每插件 {@code ClassFinder} 绑定）零耦合接入微内核。
 */
public interface ContextInitializer {

    /**
     * 对刚装配完成的插件上下文执行预初始化。
     *
     * @param context       当前插件上下文
     * @param pluginPackage 插件根包名（可能为 {@code null}）
     * @throws Throwable 初始化失败时抛出，由平台层触发完整回滚
     */
    void initialize(PluginContext context, String pluginPackage) throws Throwable;

    /**
     * 通过 {@link ServiceLoader} 发现并依次执行当前插件类加载器可见的全部 {@link ContextInitializer}。
     */
    static void runAll(PluginContext context, String pluginPackage, ClassLoader loader) throws Throwable {
        if (context == null || context.isClosed()) {
            return;
        }
        ClassLoader cl = loader != null ? loader : context.getPluginClassLoader();
        for (ContextInitializer initializer : ContextInitializerCache.get(cl)) {
            initializer.initialize(context, pluginPackage);
        }
    }
}

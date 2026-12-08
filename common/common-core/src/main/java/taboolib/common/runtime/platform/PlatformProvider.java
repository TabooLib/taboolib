package taboolib.common.runtime.platform;

import org.jetbrains.annotations.Nullable;
import taboolib.common.LifeCycle;
import taboolib.common.runtime.ContextKey;
import taboolib.common.runtime.PluginContext;

import java.io.File;

/**
 * 平台装配 SPI（由各平台实现模块通过 {@code META-INF/services/taboolib.common.runtime.platform.PlatformProvider} 注册，
 * 例如 {@code platform-bukkit} 中的 {@code BukkitRuntime}）。
 * <p>
 * 与 {@link PlatformSession}、{@link PluginContext} 一起构成入口壳与共享核之间的二进制契约：只允许追加
 * {@code default} / {@code static} 方法，不得删改已有方法签名。
 */
public interface PlatformProvider {

    /**
     * 绑定到 {@link PluginContext} 上的当前平台装配器引用，供宿主插件创建同平台热拔插子模块会话。
     */
    ContextKey<PlatformProvider> CONTEXT_KEY = ContextKey.of("PlatformProvider.current");

    /**
     * 平台名称（例如 {@code "bukkit"}、{@code "bungee"}、{@code "velocity"}）。
     *
     * @return 平台唯一标识（大小写不敏感）
     */
    String platformId();

    /**
     * 为指定 {@link PluginContext} 装配平台服务并返回生命周期驱动会话 {@link PlatformSession}。
     *
     * @param context 插件上下文
     * @return 新创建的单插件平台会话
     */
    PlatformSession open(PluginContext context);

    /**
     * 检查指定名称的原生平台插件（如 {@code Vault}、{@code PlaceholderAPI}）是否已加载于当前服务端，
     * 供轻插件容器区分平台描述文件中声明的外部平台前置与同目录轻插件依赖。
     *
     * @param pluginName 原生平台插件名
     * @return 当前平台已加载该原生插件时返回 {@code true}
     */
    default boolean isNativePluginPresent(String pluginName) {
        return false;
    }

    /**
     * 解析已加载原生平台插件的类加载器，供轻插件在声明 {@code depend} / {@code softdepend} 原生插件时直接委托加载其公开类，
     * 避免在 Paper 严格类加载隔离、Velocity、AfyBroker 等环境下因宿主并非被依赖插件而触发 {@code ClassNotFoundException} 或未声明依赖告警。
     *
     * @param pluginName 原生平台插件名
     * @return 目标原生插件的类加载器，未找到或不可用时返回 {@code null}
     */
    @Nullable
    default ClassLoader resolveNativePluginClassLoader(String pluginName) {
        return null;
    }

    /**
     * 使用当前平台原生解析器读取插件 JAR 内的平台描述文件（如 Bukkit {@code plugin.yml}、Bungee {@code bungee.yml}、
     * Velocity {@code velocity-plugin.json}、AfyBroker {@code broker.yml}）；无对应描述文件时返回 {@code null}。
     *
     * @param jarFile 待解析的插件 JAR 文件
     * @return 解析得到的平台无关插件描述符，缺少描述文件时返回 {@code null}
     * @throws Exception 描述文件损坏或读取失败时抛出
     */
    @Nullable
    default PlatformPluginDescriptor readPluginDescriptor(File jarFile) throws Exception {
        return null;
    }

    /**
     * 解析指定插件上下文对应的 {@link PlatformProvider}（优先读取上下文缓存，回退父上下文与共享 SPI 缓存）。
     *
     * @param ctx 插件上下文（可为 {@code null}）
     * @return 匹配到的平台提供者，未找到时返回 {@code null}
     */
    static PlatformProvider resolveFor(PluginContext ctx) {
        if (ctx != null) {
            PlatformProvider bound = ctx.get(CONTEXT_KEY);
            if (bound != null) {
                return bound;
            }
            PluginContext parent = ctx.getParent();
            if (parent != null) {
                PlatformProvider parentBound = parent.get(CONTEXT_KEY);
                if (parentBound != null) {
                    return parentBound;
                }
            }
            PlatformProvider discovered = PlatformProviderCache.findFirst(ctx.getPluginClassLoader());
            if (discovered != null) {
                return discovered;
            }
        }
        return PlatformProviderCache.findFirst(null);
    }

    /**
     * 入口壳统一启动入口：按 {@code platformId} 发现平台实现并装配 {@code context}，随后推进 {@link LifeCycle#CONST}、{@link LifeCycle#INIT}；
     * 任一步失败即关闭会话与上下文并原样抛出，由入口壳继续释放 {@code Launcher} 句柄。
     *
     * @param platformId 目标平台标识
     * @param context    已构造的插件上下文
     * @return 已完成 {@code CONST} 与 {@code INIT} 的活跃平台会话
     */
    static PlatformSession start(String platformId, PluginContext context) {
        PlatformSession session = null;
        try {
            PlatformProvider provider = PlatformProviderCache.find(platformId, context.getPluginClassLoader());
            if (provider == null) {
                throw new IllegalStateException("No PlatformProvider SPI provider found for '" + platformId + "'");
            }
            session = provider.open(context);
            context.putIfAbsent(CONTEXT_KEY, provider);
            session.lifeCycle(LifeCycle.CONST);
            session.lifeCycle(LifeCycle.INIT);
            return session;
        } catch (Throwable ex) {
            try {
                if (session != null) {
                    session.close();
                } else {
                    context.close();
                }
            } catch (Throwable suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }
}

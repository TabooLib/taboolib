package taboolib.common.runtime.platform;

import java.net.URLClassLoader;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按当前 L2 共享类加载器缓存 {@link PlatformProvider} SPI 实例，避免每个插件重复扫描全池 JAR；
 * 当 L2 新增模块 URL 时自动刷新，且不持有任何插件类加载器引用。
 */
final class PlatformProviderCache {

    /** 上次扫描 L2 共享类加载器时其挂载的 URL 总数（用于检测运行期新增平台模块并自动刷新缓存）。 */
    private static volatile int cachedUrlCount = -1;

    /** 已缓存的共享 SPI 平台提供者映射（小写 {@code platformId} → 实例）。 */
    private static volatile Map<String, PlatformProvider> cachedProviders;

    /** 工具类禁止实例化。 */
    private PlatformProviderCache() {
    }

    /**
     * 按 {@code platformId} 查找平台提供者：优先命中共享池缓存，未命中时回退扫描插件自身类加载器。
     *
     * @param platformId        目标平台标识（大小写不敏感）
     * @param pluginClassLoader 插件类加载器（可为 {@code null}）
     * @return 匹配到的 {@link PlatformProvider}，未找到时返回 {@code null}
     */
    static PlatformProvider find(String platformId, ClassLoader pluginClassLoader) {
        String key = platformId.toLowerCase(Locale.ROOT);
        PlatformProvider hit = loadShared().get(key);
        if (hit != null) {
            return hit;
        }
        if (pluginClassLoader != null && pluginClassLoader != PlatformProvider.class.getClassLoader()) {
            for (PlatformProvider candidate : ServiceLoader.load(PlatformProvider.class, pluginClassLoader)) {
                if (platformId.equalsIgnoreCase(candidate.platformId())) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /**
     * 查找首个可用的平台提供者（优先返回共享池缓存中的首个实现，其次回退扫描插件类加载器）。
     *
     * @param pluginClassLoader 插件类加载器（可为 {@code null}）
     * @return 首个发现的 {@link PlatformProvider}，无可用实现时返回 {@code null}
     */
    static PlatformProvider findFirst(ClassLoader pluginClassLoader) {
        Map<String, PlatformProvider> shared = loadShared();
        if (!shared.isEmpty()) {
            return shared.values().iterator().next();
        }
        if (pluginClassLoader != null && pluginClassLoader != PlatformProvider.class.getClassLoader()) {
            for (PlatformProvider candidate : ServiceLoader.load(PlatformProvider.class, pluginClassLoader)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 读取并按需刷新共享核类加载器上的 {@link PlatformProvider} SPI 缓存（双检锁，按 URL 数量变化触发重扫）。
     *
     * @return 当前共享池的平台提供者映射表
     */
    private static Map<String, PlatformProvider> loadShared() {
        ClassLoader sharedCl = PlatformProvider.class.getClassLoader();
        int count = sharedCl instanceof URLClassLoader ? ((URLClassLoader) sharedCl).getURLs().length : 0;
        Map<String, PlatformProvider> snap = cachedProviders;
        if (snap != null && cachedUrlCount == count) {
            return snap;
        }
        synchronized (PlatformProviderCache.class) {
            int current = sharedCl instanceof URLClassLoader ? ((URLClassLoader) sharedCl).getURLs().length : 0;
            if (cachedProviders != null && cachedUrlCount == current) {
                return cachedProviders;
            }
            Map<String, PlatformProvider> map = new ConcurrentHashMap<>();
            for (PlatformProvider candidate : ServiceLoader.load(PlatformProvider.class, sharedCl)) {
                map.putIfAbsent(candidate.platformId().toLowerCase(Locale.ROOT), candidate);
            }
            cachedUrlCount = current;
            cachedProviders = map;
            return map;
        }
    }
}

package taboolib.platform;

import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.ServiceLoader;

/**
 * 在共享运行时 L2（{@link URLClassLoader}）下缓存 {@link ContextInitializer} SPI 列表，
 * L2 URL 变化时自动刷新；若插件加载器自身显式覆盖了该 SPI 资源则回退按插件加载器扫描。
 */
final class ContextInitializerCache {

    private static final String SERVICE_PATH = "META-INF/services/" + ContextInitializer.class.getName();

    private static volatile int cachedUrlCount = -1;
    private static volatile List<ContextInitializer> cachedInitializers;

    private ContextInitializerCache() {
    }

    static List<ContextInitializer> get(ClassLoader fallbackLoader) {
        ClassLoader sharedCl = ContextInitializer.class.getClassLoader();
        boolean canUseSharedCache = sharedCl instanceof URLClassLoader && (fallbackLoader == null || fallbackLoader == sharedCl || (fallbackLoader instanceof URLClassLoader && ((URLClassLoader) fallbackLoader).findResource(SERVICE_PATH) == null));
        if (!canUseSharedCache) {
            return scan(fallbackLoader != null ? fallbackLoader : sharedCl);
        }
        int count = ((URLClassLoader) sharedCl).getURLs().length;
        List<ContextInitializer> snap = cachedInitializers;
        if (snap != null && cachedUrlCount == count) {
            return snap;
        }
        synchronized (ContextInitializerCache.class) {
            int current = ((URLClassLoader) sharedCl).getURLs().length;
            if (cachedInitializers != null && cachedUrlCount == current) {
                return cachedInitializers;
            }
            List<ContextInitializer> frozen = scan(sharedCl);
            cachedUrlCount = current;
            cachedInitializers = frozen;
            return frozen;
        }
    }

    private static List<ContextInitializer> scan(ClassLoader cl) {
        List<ContextInitializer> list = new ArrayList<>();
        for (ContextInitializer init : ServiceLoader.load(ContextInitializer.class, cl)) {
            list.add(init);
        }
        return Collections.unmodifiableList(list);
    }
}

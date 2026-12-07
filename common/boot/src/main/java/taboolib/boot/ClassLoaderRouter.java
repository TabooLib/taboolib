package taboolib.boot;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 宿主类加载器的无侵入嫁接器与前缀路由器。
 * <ul>
 *     <li>优先挂接宿主继承链上的 {@code libraryLoader} 字段（Spigot / Paper / Folia 1.17+），否则替换 {@link ClassLoader#getParent()}。</li>
 *     <li>路由按最长前缀优先；命中非通配前缀即进入隔离域，找不到也不回退 {@link Handle#original}，空串通配路由则允许回退。</li>
 *     <li>{@code META-INF/services/} 资源广播到全部路由目标与 {@link Handle#original}，按 URL 去重合并。</li>
 *     <li>重复嫁接会拆包旧路由器避免嵌套；{@link Handle#close()} 幂等，且仅在宿主仍指向本次 {@link Handle#router} 时还原。</li>
 * </ul>
 */
public final class ClassLoaderRouter {

    /** 工具类禁止实例化。 */
    private ClassLoaderRouter() {
    }

    /**
     * 前缀路由规则：以 {@code "."} 结尾为包前缀；否则匹配精确类名及其下级路径；空串为通配。
     */
    public static final class Route implements Comparable<Route> {

        /** 路由前缀（以 {@code "."} 结尾为包前缀，空串为通配，否则匹配精确类名及其下级）。 */
        public final String prefix;

        /** 命中本规则后委托的目标类加载器。 */
        public final ClassLoader target;

        /** 是否为空串通配路由（通配未命中时允许继续回退到 {@link Handle#original}）。 */
        final boolean wildcard;

        /** 是否为以 {@code "."} 结尾的包前缀规则。 */
        final boolean pkg;

        /**
         * 构造前缀路由规则。
         *
         * @param prefix 路由前缀（非 {@code null}，自动去除首尾空白）
         * @param target 目标类加载器（非 {@code null}）
         */
        private Route(String prefix, ClassLoader target) {
            this.prefix = Objects.requireNonNull(prefix, "prefix").trim();
            this.target = Objects.requireNonNull(target, "target");
            this.wildcard = this.prefix.isEmpty();
            this.pkg = this.prefix.endsWith(".");
        }

        /**
         * 创建指向指定类加载器的前缀路由规则。
         *
         * @param prefix 路由前缀
         * @param target 目标类加载器
         * @return 路由规则实例
         */
        public static Route of(String prefix, ClassLoader target) {
            return new Route(prefix, target);
        }

        /**
         * 创建指向指定共享租约底层类加载器的前缀路由规则。
         *
         * @param prefix 路由前缀
         * @param lease  目标共享类加载器租约
         * @return 路由规则实例
         */
        public static Route of(String prefix, ClassLoaderRegistry.Lease lease) {
            return new Route(prefix, lease.loader());
        }

        /**
         * 判断给定类名或点分资源名是否命中本路由规则。
         *
         * @param name 点分全限定类名或点分资源路径
         * @return 命中时返回 {@code true}
         */
        boolean matches(String name) {
            return wildcard || (pkg ? name.startsWith(prefix) : name.equals(prefix) || name.startsWith(prefix + "."));
        }

        /**
         * 按前缀长度降序排列（最长前缀优先匹配）。
         *
         * @param other 另一条路由规则
         * @return 负数表示本规则更长、优先级更高
         */
        @Override
        public int compareTo(Route other) {
            return Integer.compare(other.prefix.length(), prefix.length());
        }
    }

    /**
     * 路由器嫁接句柄：{@link #close()} 幂等还原宿主原有的 {@code libraryLoader} 或 {@code parent}。
     */
    public static final class Handle implements AutoCloseable {

        /** 被嫁接的宿主类加载器。 */
        public final ClassLoader target;

        /** 嫁接前宿主原有的 {@code libraryLoader} 或 {@code parent}（可为 {@code null}）。 */
        public final ClassLoader original;

        /** 本次注入的路由类加载器。 */
        public final ClassLoader router;

        /** 嫁接在 {@code libraryLoader} 字段时保存该字段句柄；嫁接在 {@code parent} 时为 {@code null}。 */
        private final Field field;

        /** 幂等关闭标记，避免重复还原宿主字段。 */
        private final AtomicBoolean closed = new AtomicBoolean();

        /**
         * 构造路由器嫁接句柄。
         *
         * @param target   宿主类加载器
         * @param original 嫁接前原有的父加载器或 {@code libraryLoader}
         * @param router   本次注入的路由类加载器
         * @param field    嫁接的 {@code libraryLoader} 字段（走 {@code parent} 时为 {@code null}）
         */
        Handle(ClassLoader target, ClassLoader original, ClassLoader router, Field field) {
            this.target = target;
            this.original = original;
            this.router = router;
            this.field = field;
        }

        /**
         * 幂等卸载路由器：仅当宿主仍指向本次 {@link #router} 时将其还原为 {@link #original}。
         */
        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            if (field != null) {
                if (ClassLoaderBridge.getObject(target, field) == router) {
                    ClassLoaderBridge.putObject(target, field, original);
                }
            } else if (target.getParent() == router) {
                ClassLoaderBridge.setParent(target, original);
            }
        }
    }

    /**
     * 将路由表嫁接到宿主类加载器。
     *
     * @param target 宿主类加载器
     * @param routes 路由规则列表
     * @return 可关闭的嫁接句柄
     * @throws IllegalStateException {@code Unsafe} 不可用或无法写入宿主字段时抛出
     */
    public static Handle attach(ClassLoader target, List<Route> routes) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(routes, "routes");
        if (!ClassLoaderBridge.hasUnsafe()) {
            throw new IllegalStateException("Unsafe unavailable");
        }
        Field libField = ClassLoaderBridge.findField(target.getClass(), "libraryLoader");
        if (libField != null && libField.getType().isAssignableFrom(Router.class)) {
            Router router = new Router(unwrap((ClassLoader) ClassLoaderBridge.getObject(target, libField)), routes);
            ClassLoaderBridge.putObject(target, libField, router);
            return new Handle(target, router.original, router, libField);
        }
        Router router = new Router(unwrap(target.getParent()), routes);
        if (!ClassLoaderBridge.setParent(target, router)) {
            throw new IllegalStateException("Cannot attach on " + target.getClass().getName());
        }
        return new Handle(target, router.original, router, null);
    }

    /**
     * 实际执行前缀路由的类加载器；继承 {@link URLClassLoader} 以兼容声明为 {@code URLClassLoader} 类型的 {@code libraryLoader} 字段。
     */
    private static final class Router extends URLClassLoader {

        static {
            ClassLoader.registerAsParallelCapable();
        }

        /** 嫁接前宿主原有的父加载器或 {@code libraryLoader}（未进入隔离域时回退使用）。 */
        final ClassLoader original;

        /** 按前缀长度降序排列的路由规则快照。 */
        private final Route[] routes;

        /**
         * 构造内部路由加载器。
         *
         * @param original 宿主原有的父加载器或 {@code libraryLoader}
         * @param list     路由规则列表
         */
        Router(ClassLoader original, List<Route> list) {
            super(new URL[0], null);
            this.original = original;
            this.routes = list.toArray(new Route[0]);
            Arrays.sort(routes);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            boolean isolated = false;
            for (Route r : routes) {
                if (!r.matches(name)) {
                    continue;
                }
                isolated |= !r.wildcard;
                try {
                    Class<?> c = r.target.loadClass(name);
                    if (resolve) {
                        resolveClass(c);
                    }
                    return c;
                } catch (ClassNotFoundException ignored) {
                }
            }
            if (!isolated && original != null) {
                return original.loadClass(name);
            }
            throw new ClassNotFoundException(name);
        }

        @Override
        public URL getResource(String name) {
            for (Route r : routes) {
                URL url = hits(r, name) ? r.target.getResource(name) : null;
                if (url != null) {
                    return url;
                }
            }
            return original != null ? original.getResource(name) : null;
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            Map<String, URL> merged = new LinkedHashMap<>();
            // 同一目标可能被多条路由复用，按引用去重
            Set<ClassLoader> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Route r : routes) {
                if (hits(r, name) && visited.add(r.target)) {
                    collect(r.target.getResources(name), merged);
                }
            }
            if (original != null && visited.add(original)) {
                collect(original.getResources(name), merged);
            }
            return Collections.enumeration(merged.values());
        }

        /**
         * 判断资源路径是否应路由到指定规则：{@code META-INF/services/} 始终广播，其余按点分前缀匹配。
         *
         * @param r        待检路由规则
         * @param resource 斜杠分隔资源路径
         * @return 需要查询该规则目标时返回 {@code true}
         */
        private static boolean hits(Route r, String resource) {
            return resource.startsWith("META-INF/services/") || r.matches(resource.replace('/', '.'));
        }

        /**
         * 将枚举中的资源 URL 按外部字符串形式去重合并进目标映射。
         *
         * @param e   来源 URL 枚举（可为 {@code null}）
         * @param out 保序去重输出表
         */
        private static void collect(Enumeration<URL> e, Map<String, URL> out) {
            while (e != null && e.hasMoreElements()) {
                URL url = e.nextElement();
                out.putIfAbsent(url.toExternalForm(), url);
            }
        }
    }

    /**
     * 若给定的加载器本身是旧的 {@link Router}，拆包返回其底层 {@code original} 以避免多层嵌套。
     *
     * @param cl 原加载器引用
     * @return 拆包后的原始加载器
     */
    private static ClassLoader unwrap(ClassLoader cl) {
        return cl instanceof Router ? ((Router) cl).original : cl;
    }
}

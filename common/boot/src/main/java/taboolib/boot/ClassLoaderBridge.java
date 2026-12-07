package taboolib.boot;

import sun.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 底层 JVM / {@link ClassLoader} 跨加载器桥接工具（纯 JDK 8+，零业务语义）。
 * <p>
 * 统一封装 {@code Unsafe}、受信任的 {@code MethodHandles.Lookup#IMPL_LOOKUP}、
 * 跨加载器共享根映射（{@link #sharedMap(String)}）、{@code URLClassLoader#addURL} 动态挂载、
 * {@code ClassLoader#parent} 改写以及新建加载器 {@code AccessControlContext} 清理。
 */
@SuppressWarnings("unchecked")
public final class ClassLoaderBridge {

    /**
     * 全部跨加载器共享状态的唯一系统属性根键；以 {@code String.join} 拼接以免被包重定位改写为不同字面量。
     */
    private static final String ROOT_PROP = String.join(".", "taboolib", "shared", "v1");

    /** {@code sun.misc.Unsafe} 实例，用于读写受限字段（不可用时为 {@code null}）。 */
    private static final Unsafe UNSAFE;

    /** 受信任的 {@code MethodHandles.Lookup#IMPL_LOOKUP}，用于修改 {@link ClassLoader#getParent()} 与调用 {@code URLClassLoader#addURL}。 */
    private static final MethodHandles.Lookup IMPL_LOOKUP;

    /** 通过 {@code IMPL_LOOKUP} 解析的 {@link URLClassLoader#addURL(URL)} 方法句柄。 */
    private static final MethodHandle ADD_URL;

    static {
        Unsafe unsafe = null;
        MethodHandles.Lookup lookup = null;
        MethodHandle addUrl = null;
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            unsafe = (Unsafe) f.get(null);
            // 读取受信任的 IMPL_LOOKUP，供 ClassLoader#parent 写入与 URLClassLoader#addURL 调用
            Field lf = MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
            lookup = (MethodHandles.Lookup) unsafe.getObject(unsafe.staticFieldBase(lf), unsafe.staticFieldOffset(lf));
            if (lookup != null) {
                addUrl = lookup.findVirtual(URLClassLoader.class, "addURL", MethodType.methodType(void.class, URL.class));
            }
        } catch (Throwable ignored) {
        }
        UNSAFE = unsafe;
        IMPL_LOOKUP = lookup;
        ADD_URL = addUrl;
    }

    /** 工具类禁止实例化。 */
    private ClassLoaderBridge() {
    }

    /**
     * 获取根键 {@link #ROOT_PROP} 下名为 {@code namespace} 的跨加载器共享映射（键与容器均为引导类加载器类型）。
     * 全部共享状态（共享注册表、下载锁、运行时状态等）都应经此分区，不再另占系统属性键。
     *
     * @param namespace 命名空间名称
     * @return 跨加载器共享的并发映射
     */
    public static ConcurrentHashMap<String, Object> sharedMap(String namespace) {
        Properties props = System.getProperties();
        Object root = props.get(ROOT_PROP);
        if (!(root instanceof ConcurrentMap)) {
            synchronized (props) {
                root = props.get(ROOT_PROP);
                if (!(root instanceof ConcurrentMap)) {
                    root = new ConcurrentHashMap<String, Object>();
                    props.put(ROOT_PROP, root);
                }
            }
        }
        return (ConcurrentHashMap<String, Object>) ((ConcurrentMap<String, Object>) root).computeIfAbsent(namespace, k -> new ConcurrentHashMap<String, Object>());
    }

    /**
     * 通过 {@code IMPL_LOOKUP} 调用受保护的 {@code URLClassLoader#addURL}，无需 {@code --add-opens}。
     *
     * @param loader 目标 {@link URLClassLoader}
     * @param url    待追加的 URL
     * @throws IllegalStateException 无法解析或调用 {@code addURL} 时抛出
     */
    public static void addUrl(URLClassLoader loader, URL url) {
        Objects.requireNonNull(loader, "loader");
        Objects.requireNonNull(url, "url");
        if (ADD_URL == null) {
            throw new IllegalStateException("Cannot resolve URLClassLoader#addURL");
        }
        try {
            ADD_URL.invokeExact(loader, url);
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot add URL: " + url, e);
        }
    }

    /**
     * 返回当前 JVM 中 {@code sun.misc.Unsafe} 是否可用。
     *
     * @return 可用返回 {@code true}
     */
    static boolean hasUnsafe() {
        return UNSAFE != null;
    }

    /**
     * 使用 {@code Unsafe} 读取实例字段的值。
     *
     * @param target 目标实例
     * @param field  字段描述符
     * @return 字段当前值
     */
    static Object getObject(Object target, Field field) {
        return UNSAFE.getObject(target, UNSAFE.objectFieldOffset(field));
    }

    /**
     * 使用 {@code Unsafe} 写入实例字段的值。
     *
     * @param target 目标实例
     * @param field  字段描述符
     * @param value  新值
     */
    static void putObject(Object target, Field field, Object value) {
        UNSAFE.putObject(target, UNSAFE.objectFieldOffset(field), value);
    }

    /**
     * 沿类继承链向上查找指定名称的声明字段。
     *
     * @param type 起始类
     * @param name 字段名
     * @return 找到的字段句柄，不存在时返回 {@code null}
     */
    static Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    /**
     * 修改目标类加载器的 {@code parent} 字段（优先使用 {@link #IMPL_LOOKUP}，失败时回退 {@link #UNSAFE}）。
     *
     * @param target    目标类加载器
     * @param newParent 新的父加载器
     * @return 写入成功返回 {@code true}
     */
    static boolean setParent(ClassLoader target, ClassLoader newParent) {
        if (IMPL_LOOKUP != null) {
            try {
                IMPL_LOOKUP.findSetter(ClassLoader.class, "parent", ClassLoader.class).invokeExact(target, newParent);
                return true;
            } catch (Throwable ignored) {
            }
        }
        Field f = findField(target.getClass(), "parent");
        if (f != null && UNSAFE != null) {
            UNSAFE.putObject(target, UNSAFE.objectFieldOffset(f), newParent);
            return true;
        }
        return false;
    }

    /**
     * 清空新建 {@link URLClassLoader} 中捕获的 {@code AccessControlContext}（{@code acc} 与 {@code ucp.acc}），
     * 防止共享加载器强引用首个创建者的插件类加载器导致卸载无法 GC。
     *
     * @param loader 目标 {@link URLClassLoader}
     */
    static void clearAccessControlContext(URLClassLoader loader) {
        if (UNSAFE == null || loader == null) {
            return;
        }
        clearField(loader, URLClassLoader.class, "acc");
        try {
            Field ucpField = URLClassLoader.class.getDeclaredField("ucp");
            Object ucp = UNSAFE.getObject(loader, UNSAFE.objectFieldOffset(ucpField));
            if (ucp != null) {
                clearField(ucp, ucp.getClass(), "acc");
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 使用 {@code Unsafe} 将目标对象的指定声明字段置为 {@code null}，忽略不存在或访问受限异常。
     *
     * @param target 目标实例
     * @param owner  字段声明类
     * @param field  字段名
     */
    private static void clearField(Object target, Class<?> owner, String field) {
        try {
            Field f = owner.getDeclaredField(field);
            UNSAFE.putObject(target, UNSAFE.objectFieldOffset(f), null);
        } catch (Throwable ignored) {
        }
    }
}

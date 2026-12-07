package taboolib.boot;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JVM 级跨 {@link ClassLoader} 共享类加载器注册表（线程安全）。
 * <p>
 * 多个插件各自内嵌本类副本时，注册表条目仅由纯 JDK 容器构成并挂在 {@link ClassLoaderBridge#sharedMap(String)}
 * 的 {@value #LOADERS} 分区下，因此同一 {@code id} 总能解析到同一个底层 {@link URLClassLoader}。
 * 每次调用 {@link #acquire} 返回一份可关闭的 {@link Lease} 租约，按 {@code holder} 可重入计数，
 * 仅在最后一个持有者释放时摘除并关闭底层加载器。
 * <p>
 * 记录结构（{@code loader} / {@code urls} / {@code holders} / {@code closed}）是各副本间的隐式协议：
 * 只允许新增键，任何不兼容改动必须提升 {@link ClassLoaderBridge} 根键版本号。
 */
@SuppressWarnings("unchecked")
public final class ClassLoaderRegistry {

    /** 存放共享类加载器记录的命名空间键名。 */
    private static final String LOADERS = "loaders";

    /** 工具类禁止实例化。 */
    private ClassLoaderRegistry() {
    }

    /**
     * 单次共享（或私有）类加载器的使用租约句柄（线程安全、可幂等关闭）。
     */
    public static final class Lease implements AutoCloseable {

        /** 共享类加载器 ID；私有隔离加载器为 {@code null}。 */
        private final String id;

        /** 本份租约的持有者标识；私有隔离加载器为 {@code null}。 */
        private final String holder;

        /** 全局注册表中的底层记录映射（含 {@code loader} / {@code urls} / {@code holders} / {@code closed}）。 */
        private final ConcurrentMap<String, Object> record;

        /** 底层 {@link URLClassLoader} 实例。 */
        private final URLClassLoader loader;

        /** 已挂载 URL 外部字符串集合（用于幂等去重）。 */
        private final Set<String> urls;

        /** 持有者重入计数表（归零时摘除并关闭）。 */
        private final ConcurrentMap<String, Integer> holders;

        /** 本租约句柄是否已释放（保证 {@link #close()} 幂等）。 */
        private final AtomicBoolean released = new AtomicBoolean();

        /**
         * 基于底层记录构造租约句柄。
         *
         * @param id     共享注册 ID（私有隔离实例为 {@code null}）
         * @param holder 持有者标识（私有隔离实例为 {@code null}）
         * @param record 状态记录映射
         */
        Lease(String id, String holder, ConcurrentMap<String, Object> record) {
            this.id = id;
            this.holder = holder;
            this.record = record;
            this.loader = (URLClassLoader) record.get("loader");
            this.urls = (Set<String>) record.get("urls");
            this.holders = (ConcurrentMap<String, Integer>) record.get("holders");
        }

        /**
         * 返回共享注册标识；私有隔离租约为 {@code null}。
         *
         * @return 共享注册 ID 或 {@code null}
         */
        public String id() {
            return id;
        }

        /**
         * 返回底层 {@link URLClassLoader} 实例。
         *
         * @return 底层类加载器
         */
        public URLClassLoader loader() {
            return loader;
        }

        /**
         * 返回当前存活的不同持有者数量。
         *
         * @return 持有者计数
         */
        public int holderCount() {
            return holders.size();
        }

        /**
         * 幂等挂载本地 JAR 文件。
         *
         * @param jar 待挂载的 JAR 文件
         * @return 首次挂载返回 {@code true}，已挂载时返回 {@code false}
         * @throws IOException URL 转换失败时抛出
         */
        public boolean addJar(File jar) throws IOException {
            return addUrl(jar.toURI().toURL());
        }

        /**
         * 幂等挂载 URL。
         *
         * @param url 待挂载的 URL
         * @return 首次挂载返回 {@code true}，已挂载时返回 {@code false}
         * @throws IllegalStateException 本租约已释放或底层加载器已关闭时抛出
         */
        public boolean addUrl(URL url) {
            String key = url.toExternalForm();
            // 与 close() 在同一把锁下互斥，避免向正在关闭的加载器追加 URL
            synchronized (record) {
                if (released.get() || record.containsKey("closed")) {
                    throw new IllegalStateException("ClassLoaderRegistry lease " + (id != null ? id : "<isolated>") + " is closed");
                }
                if (!urls.add(key)) {
                    return false;
                }
                try {
                    ClassLoaderBridge.addUrl(loader, url);
                    return true;
                } catch (RuntimeException e) {
                    urls.remove(key);
                    throw e;
                }
            }
        }

        /**
         * 幂等释放本份租约；共享加载器仅在最后一个持有者释放时才摘除并关闭。
         *
         * @throws IOException 关闭底层 {@link URLClassLoader} 失败时抛出
         */
        @Override
        public void close() throws IOException {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            synchronized (record) {
                if (record.containsKey("closed")) {
                    return;
                }
                if (id != null) {
                    holders.computeIfPresent(holder, (k, n) -> n > 1 ? n - 1 : null);
                    if (!holders.isEmpty() || !ClassLoaderBridge.sharedMap(LOADERS).remove(id, record)) {
                        return;
                    }
                }
                record.put("closed", Boolean.TRUE);
            }
            loader.close();
        }
    }

    /**
     * 获取或创建 {@code id} 对应的共享类加载器并为 {@code holder} 登记一份租约；
     * 条目已存在时忽略 {@code parent}，同一 {@code holder} 每次获取都需对应一次 {@link Lease#close()}。
     *
     * @param id     共享注册唯一标识
     * @param parent 新建加载器时的父加载器
     * @param holder 租约持有者标识
     * @return 共享类加载器租约句柄
     */
    public static Lease acquire(String id, ClassLoader parent, String holder) {
        return acquire(id, parent, holder, true);
    }

    /**
     * 仅在 {@code id} 对应的共享类加载器已存在且未关闭时为 {@code holder} 登记租约，否则返回 {@code null}（不创建新条目）。
     *
     * @param id     共享注册唯一标识
     * @param holder 租约持有者标识
     * @return 租约句柄，条目不存在或已关闭时返回 {@code null}
     */
    public static Lease acquireExisting(String id, String holder) {
        return acquire(id, null, holder, false);
    }

    /**
     * 创建不进入全局注册表的私有隔离加载器租约，{@link Lease#close()} 时立即关闭。
     *
     * @param parent 私有加载器父加载器
     * @return 私有隔离租约句柄
     */
    public static Lease isolated(ClassLoader parent) {
        return new Lease(null, null, createRecord(parent));
    }

    /**
     * 按存活的共享类加载器实例反查其注册 ID；若未登记或已摘除则返回 {@code null}。
     *
     * @param loader 待查询的类加载器实例
     * @return 注册 ID，未命中时返回 {@code null}
     */
    public static String findId(ClassLoader loader) {
        if (loader == null) {
            return null;
        }
        for (Map.Entry<String, Object> entry : ClassLoaderBridge.sharedMap(LOADERS).entrySet()) {
            if (entry.getValue() instanceof ConcurrentMap && ((ConcurrentMap<?, ?>) entry.getValue()).get("loader") == loader) {
                return entry.getKey();
            }
        }
        return null;
    }

    /**
     * 为当前全部未关闭且 ID 以 {@code idPrefix} 开头的共享条目原子追加临时保活租约
     * （例如开发期热重载全服最后一个插件时防止共享层被卸载关闭）。
     * 调用方应在 {@code try-with-resources} 中使用返回的句柄，退出时幂等释放全部临时租约。
     *
     * @param idPrefix 注册 ID 前缀过滤条件（如 {@code "taboolib:"}）
     * @param holder   临时租约持有者标识
     * @return 用于批量释放临时租约的可关闭句柄
     */
    public static AutoCloseable pinAll(String idPrefix, String holder) {
        Objects.requireNonNull(idPrefix, "idPrefix");
        Objects.requireNonNull(holder, "holder");
        List<Lease> pinned = new ArrayList<>();
        for (String id : ClassLoaderBridge.sharedMap(LOADERS).keySet()) {
            if (!id.startsWith(idPrefix)) {
                continue;
            }
            Lease lease = acquireExisting(id, holder);
            if (lease != null) {
                pinned.add(lease);
            }
        }
        AtomicBoolean released = new AtomicBoolean(false);
        return () -> {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            for (Lease lease : pinned) {
                try {
                    lease.close();
                } catch (Throwable ignored) {
                }
            }
        };
    }

    /**
     * 强制摘除并关闭全部 ID 以 {@code idPrefix} 开头的共享条目（无视剩余租约，仅供测试清理）。
     * 记录先标记 {@code closed}，残留租约随后的 {@link Lease#addUrl(URL)} 会明确失败而不是静默写入已关闭的加载器。
     *
     * @param idPrefix 注册 ID 前缀过滤条件
     * @return 实际关闭的共享条目数量
     */
    public static int forceCloseAll(String idPrefix) {
        ConcurrentMap<String, Object> registry = ClassLoaderBridge.sharedMap(LOADERS);
        int count = 0;
        for (String id : registry.keySet()) {
            if (!id.startsWith(idPrefix)) {
                continue;
            }
            Object value = registry.remove(id);
            if (!(value instanceof ConcurrentMap)) {
                continue;
            }
            ConcurrentMap<String, Object> rec = (ConcurrentMap<String, Object>) value;
            synchronized (rec) {
                if (rec.putIfAbsent("closed", Boolean.TRUE) != null) {
                    continue;
                }
            }
            closeQuietly((URLClassLoader) rec.get("loader"));
            count++;
        }
        return count;
    }

    /**
     * 共享条目获取核心实现：支持按需新建与并发竞争重试，确保不落在正在关闭的旧记录上。
     *
     * @param id     共享注册 ID
     * @param parent 新建加载器时的父加载器
     * @param holder 持有者标识
     * @param create 条目不存在时是否创建
     * @return 租约句柄；{@code create=false} 且条目不存在时返回 {@code null}
     */
    private static Lease acquire(String id, ClassLoader parent, String holder, boolean create) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(holder, "holder");
        ConcurrentMap<String, Object> registry = ClassLoaderBridge.sharedMap(LOADERS);
        while (true) {
            ConcurrentMap<String, Object> rec = (ConcurrentMap<String, Object>) registry.get(id);
            if (rec == null) {
                if (!create) {
                    return null;
                }
                ConcurrentMap<String, Object> created = createRecord(parent);
                rec = (ConcurrentMap<String, Object>) registry.putIfAbsent(id, created);
                if (rec != null) {
                    // 并发竞争落败，释放冗余加载器
                    closeQuietly((URLClassLoader) created.get("loader"));
                } else {
                    rec = created;
                }
            }
            synchronized (rec) {
                // 落在正在关闭或已被摘除的旧记录上时重试
                if (registry.get(id) != rec || rec.containsKey("closed")) {
                    continue;
                }
                ((ConcurrentMap<String, Integer>) rec.get("holders")).merge(holder, 1, Integer::sum);
                return new Lease(id, holder, rec);
            }
        }
    }

    /**
     * 创建新的注册记录并清空新建 {@link URLClassLoader} 中捕获的 {@code AccessControlContext}，防止强引用首个创建者的插件类加载器。
     *
     * @param parent 新加载器的父加载器
     * @return 初始化后的状态记录映射
     */
    private static ConcurrentMap<String, Object> createRecord(ClassLoader parent) {
        URLClassLoader cl = new URLClassLoader(new URL[0], parent);
        ClassLoaderBridge.clearAccessControlContext(cl);
        ConcurrentMap<String, Object> rec = new ConcurrentHashMap<>();
        rec.put("loader", cl);
        rec.put("urls", Collections.newSetFromMap(new ConcurrentHashMap<>()));
        rec.put("holders", new ConcurrentHashMap<String, Integer>());
        return rec;
    }

    /**
     * 静默关闭 {@link URLClassLoader}，忽略 {@link IOException}。
     *
     * @param cl 待关闭类加载器
     */
    private static void closeQuietly(URLClassLoader cl) {
        try {
            cl.close();
        } catch (IOException ignored) {
        }
    }
}

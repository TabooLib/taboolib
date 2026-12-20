package taboolib.common5;

import taboolib.common.TabooLib;
import taboolib.common.platform.Ghost;
import taboolib.common.runtime.PluginContext;
import taboolib.common.runtime.ScopedContext;
import taboolib.common.runtime.kernel.KernelHooks;
import taboolib.common.runtime.kernel.KernelHostHandler;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 文件改动监听工具（共享运行时多插件安全版）：
 * <ul>
 *   <li>单守护线程 + 惰性启停，零 {@code commons-lang3} 外部依赖；</li>
 *   <li>全服单例 {@link #INSTANCE} 通过 {@link KernelHooks} 仅在最后一个存活插件关闭时释放，
 *       避免任一插件或子模块热卸载时掐断其他插件的配置文件监听；</li>
 *   <li>支持同文件多监听器共存、自动捕获并传播 {@link PluginContext} 及卸载自动注销；</li>
 *   <li>释放后若后续再次注册监听可自动重启底层 {@link WatchService} 与守护线程。</li>
 * </ul>
 *
 * @author lzzelAliz
 */
@Ghost
public class FileWatcher {

    /**
     * 文件监听器单例（全局共享，随内核全部插件退出时释放）
     */
    public final static FileWatcher INSTANCE = new FileWatcher(500, true);

    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(0);

    private final int interval;
    private final boolean kernelManaged;
    private final Object lifecycleLock = new Object();

    /**
     * 当前已注册的文件监听器列表（规范化路径 -> 同文件监听器列表，互不覆盖）
     */
    private final Map<File, CopyOnWriteArrayList<FileListener>> fileListenerMap = new ConcurrentHashMap<>();

    private volatile ScheduledExecutorService executorService;
    private volatile WatchService watchService;
    private volatile boolean kernelHookRegistered;

    public FileWatcher(int interval) {
        this(interval, false);
    }

    private FileWatcher(int interval, boolean kernelManaged) {
        this.interval = interval;
        this.kernelManaged = kernelManaged;
    }

    private WatchService ensureStarted() {
        WatchService ws = this.watchService;
        if (ws != null && executorService != null && !executorService.isShutdown()) {
            return ws;
        }
        synchronized (lifecycleLock) {
            if (this.watchService != null && executorService != null && !executorService.isShutdown()) {
                return this.watchService;
            }
            WatchService created;
            try {
                created = FileSystems.getDefault().newWatchService();
            } catch (IOException e) {
                TabooLib.warning(TabooLib.t(
                        "FileWatcher 初始化失败，文件自动重载功能不可用: " + e.getMessage(),
                        "FileWatcher failed to initialize, auto-reload is unavailable: " + e.getMessage()
                ));
                return null;
            }
            ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "TConfigWatcherService-" + THREAD_COUNTER.incrementAndGet());
                thread.setDaemon(true);
                thread.setUncaughtExceptionHandler((t, e) -> e.printStackTrace());
                return thread;
            });
            this.watchService = created;
            this.executorService = exec;
            exec.scheduleAtFixedRate(() -> pollEvents(created), Math.min(interval, 500), interval, TimeUnit.MILLISECONDS);
            if (kernelManaged && !kernelHookRegistered) {
                kernelHookRegistered = true;
                KernelHooks.registerKernelHandler(new KernelHostHandler() {
                    @Override
                    public String id() {
                        return "taboolib:file-watcher";
                    }

                    @Override
                    public void onKernelStart(PluginContext hostContext) {
                    }

                    @Override
                    public void onHostHandoff(PluginContext oldHost, PluginContext newHost) {
                    }

                    @Override
                    public void onKernelStop(PluginContext lastHost) {
                        release();
                    }
                });
            }
            return created;
        }
    }

    private void pollEvents(WatchService ws) {
        WatchKey key;
        while ((key = ws.poll()) != null) {
            WatchKey finalKey = key;
            key.pollEvents().forEach(event -> {
                if (event.context() instanceof Path) {
                    Path changedPath = (Path) event.context();
                    Path watchedPath = (Path) finalKey.watchable();
                    Path fullChangedPath = watchedPath.resolve(changedPath);
                    for (Map.Entry<File, CopyOnWriteArrayList<FileListener>> entry : fileListenerMap.entrySet()) {
                        File fileKey = entry.getKey();
                        for (FileListener listener : entry.getValue()) {
                            if (listener.owner != null && listener.owner.isClosed()) {
                                removeListenerEntry(fileKey, listener);
                                continue;
                            }
                            try {
                                if (listener.owner != null) {
                                    ScopedContext.runWith(listener.owner, () -> listener.handleEvent(fullChangedPath));
                                } else {
                                    listener.handleEvent(fullChangedPath);
                                }
                            } catch (Throwable ex) {
                                ex.printStackTrace();
                            }
                        }
                    }
                }
            });
            key.reset();
        }
    }

    private static File normalize(File file) {
        try {
            return file.getCanonicalFile();
        } catch (IOException ignored) {
            return file.getAbsoluteFile();
        }
    }

    /**
     * 添加简单的文件监听器
     *
     * @param file     要监听的文件
     * @param runnable 文件变动时执行的操作
     */
    public void addSimpleListener(File file, Consumer<File> runnable) {
        addSimpleListener(file, runnable, false);
    }

    /**
     * 添加简单的文件监听器
     *
     * @param file           要监听的文件
     * @param runnable       文件变动时执行的操作
     * @param runImmediately 是否在添加监听器时立即执行一次
     */
    public void addSimpleListener(File file, Consumer<File> runnable, boolean runImmediately) {
        addSimpleListener(file, runnable, runImmediately, ScopedContext.currentOrNull());
    }

    /**
     * 添加绑定指定 {@link PluginContext} 的文件监听器（卸载时自动注销，回调自动传播上下文）
     *
     * @param file           要监听的文件
     * @param runnable       文件变动时执行的操作
     * @param runImmediately 是否在添加监听器时立即执行一次
     * @param owner          所属插件上下文（可为 {@code null}，退回无上下文兼容模式）
     */
    public void addSimpleListener(File file, Consumer<File> runnable, boolean runImmediately, PluginContext owner) {
        if (file == null || runnable == null) {
            return;
        }
        if (owner != null && owner.isClosed()) {
            return;
        }
        WatchService ws = ensureStarted();
        if (ws == null) {
            return;
        }
        if (runImmediately) {
            if (owner != null) {
                ScopedContext.runWith(owner, () -> runnable.accept(file));
            } else {
                runnable.accept(file);
            }
        }
        File key = normalize(file);
        FileListener created;
        synchronized (lifecycleLock) {
            if (owner != null && owner.isClosed()) {
                return;
            }
            try {
                created = new FileListener(key, runnable, ws, owner);
                fileListenerMap.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(created);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
        if (owner != null) {
            created.attachRegistration(owner.registerCloseable(() -> removeListenerEntry(key, created)));
        }
    }

    /**
     * 移除文件的监听器（若当前线程绑定了 {@link PluginContext}，仅移除该插件注册的监听器）
     *
     * @param file 要移除监听的文件
     */
    public void removeListener(File file) {
        removeListener(file, ScopedContext.currentOrNull());
    }

    /**
     * 移除指定插件在某文件上的监听器；当 {@code owner == null} 时移除该文件的全部监听器
     *
     * @param file  要移除监听的文件
     * @param owner 目标插件上下文（为 {@code null} 时移除全部）
     */
    public void removeListener(File file, PluginContext owner) {
        if (file == null) {
            return;
        }
        synchronized (lifecycleLock) {
            File normalized = normalize(file);
            removeListenersForKey(normalized, owner);
            if (!normalized.equals(file)) {
                removeListenersForKey(file, owner);
            }
        }
    }

    private void removeListenersForKey(File key, PluginContext owner) {
        if (owner == null) {
            CopyOnWriteArrayList<FileListener> removed = fileListenerMap.remove(key);
            if (removed != null) {
                for (FileListener listener : removed) {
                    listener.detachContext();
                    cancelIfUnreferenced(listener);
                }
            }
            return;
        }
        CopyOnWriteArrayList<FileListener> list = fileListenerMap.get(key);
        if (list == null) {
            return;
        }
        List<FileListener> toRemove = new ArrayList<>();
        for (FileListener listener : list) {
            if (listener.owner == owner) {
                toRemove.add(listener);
            }
        }
        if (!toRemove.isEmpty()) {
            list.removeAll(toRemove);
            if (list.isEmpty()) {
                fileListenerMap.remove(key, list);
            }
            for (FileListener listener : toRemove) {
                listener.detachContext();
                cancelIfUnreferenced(listener);
            }
        }
    }

    private void removeListenerEntry(File key, FileListener target) {
        synchronized (lifecycleLock) {
            CopyOnWriteArrayList<FileListener> list = fileListenerMap.get(key);
            if (list != null && list.remove(target)) {
                if (list.isEmpty()) {
                    fileListenerMap.remove(key, list);
                }
                target.detachContext();
                cancelIfUnreferenced(target);
            }
        }
    }

    /**
     * 仅当同一目录下不再有任何活跃监听器时才取消共享的 {@link WatchKey}，
     * 防止移除某一个文件监听（如 config.yml）时误伤同目录下的其他文件监听（如 lang.yml）。
     */
    private void cancelIfUnreferenced(FileListener removed) {
        for (CopyOnWriteArrayList<FileListener> listeners : fileListenerMap.values()) {
            for (FileListener active : listeners) {
                if (active.watchedDir.equals(removed.watchedDir)) {
                    return;
                }
            }
        }
        removed.cancel();
    }

    /**
     * 释放资源（释放后若再次注册监听会自动重建守护线程与 {@link WatchService}）
     */
    public void release() {
        ScheduledExecutorService exec;
        WatchService ws;
        synchronized (lifecycleLock) {
            exec = this.executorService;
            ws = this.watchService;
            this.executorService = null;
            this.watchService = null;
        }
        for (CopyOnWriteArrayList<FileListener> listeners : fileListenerMap.values()) {
            listeners.forEach(FileListener::cancel);
        }
        fileListenerMap.clear();
        if (exec != null) {
            exec.shutdownNow();
        }
        if (ws != null) {
            try {
                ws.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * 监听器对象
     */
    static class FileListener {

        final File file;
        final Path watchedDir;
        final Consumer<File> callback;
        final WatchKey watchKey;
        final PluginContext owner;
        private volatile boolean detached;
        private volatile AutoCloseable contextRegistration;

        FileListener(File file, Consumer<File> callback, WatchService watchService, PluginContext owner) throws IOException {
            this.file = file;
            this.callback = callback;
            this.owner = owner;
            Path path;
            if (this.file.isDirectory()) {
                path = this.file.toPath();
            } else {
                path = this.file.getParentFile().toPath();
            }
            this.watchedDir = path.toAbsolutePath().normalize();
            watchKey = path.register(
                    watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_DELETE,
                    StandardWatchEventKinds.ENTRY_MODIFY
            );
        }

        public void handleEvent(Path fullChangedPath) {
            // 监听目录
            if (file.isDirectory()) {
                try {
                    Path normalized = fullChangedPath.toAbsolutePath().normalize();
                    Path root = file.toPath().toAbsolutePath().normalize();
                    if (normalized.startsWith(root)) {
                        callback.accept(fullChangedPath.toFile());
                    }
                } catch (IllegalArgumentException ignored) {
                }
            }
            // 监听文件
            else if (isSameFile(fullChangedPath, file.toPath())) {
                callback.accept(fullChangedPath.toFile());
            }
        }

        public boolean isSameFile(Path path1, Path path2) {
            try {
                return Files.isSameFile(path1, path2);
            } catch (IOException e) {
                return path1.toAbsolutePath().normalize().equals(path2.toAbsolutePath().normalize());
            }
        }

        void attachRegistration(AutoCloseable registration) {
            if (registration == null) {
                return;
            }
            if (detached) {
                closeQuietly(registration);
                return;
            }
            contextRegistration = registration;
            if (detached) {
                contextRegistration = null;
                closeQuietly(registration);
            }
        }

        void detachContext() {
            detached = true;
            AutoCloseable registration = contextRegistration;
            contextRegistration = null;
            if (registration != null) {
                closeQuietly(registration);
            }
        }

        private static void closeQuietly(AutoCloseable registration) {
            try {
                registration.close();
            } catch (Throwable ignored) {
            }
        }

        public void cancel() {
            detachContext();
            watchKey.cancel();
        }
    }
}

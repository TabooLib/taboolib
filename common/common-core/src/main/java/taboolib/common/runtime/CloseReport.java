package taboolib.common.runtime;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/** 有界卸载记录。只保存文本与弱引用，避免诊断数据反向保活插件。 */
public final class CloseReport {

    private static final ArrayDeque<CloseReport> HISTORY = new ArrayDeque<>();
    private static final int LIMIT = 64;
    private final String pluginId;
    private final WeakReference<ClassLoader> loader;
    private final long started = System.nanoTime();
    private final int registered;
    private final AtomicInteger failed = new AtomicInteger();
    private final AtomicInteger late = new AtomicInteger();
    private volatile String lastFailure;
    private volatile long finished;

    CloseReport(String pluginId, ClassLoader loader, int registered) {
        this.pluginId = pluginId;
        this.loader = new WeakReference<>(loader);
        this.registered = registered;
    }

    void recordFailure(AutoCloseable resource, Throwable failure) {
        failed.incrementAndGet();
        lastFailure = resource.getClass().getName() + " -> " + failure.getClass().getName();
        Logger.getLogger("TabooLib").log(Level.SEVERE, "Cleanup failed for " + pluginId + ": " + lastFailure, failure);
    }

    void recordLate() {
        late.incrementAndGet();
    }

    void finish() {
        finished = System.nanoTime();
        synchronized (HISTORY) {
            if (HISTORY.size() >= LIMIT) HISTORY.removeLast();
            HISTORY.addFirst(this);
        }
    }

    public static List<CloseReport> recent() {
        synchronized (HISTORY) {
            return new ArrayList<>(HISTORY);
        }
    }

    public int getFailed() {
        return failed.get();
    }

    public int getLate() {
        return late.get();
    }

    public boolean isLoaderReachable() {
        return loader.get() != null;
    }

    public String getState() {
        if (finished == 0) return "CLOSING";
        return failed.get() == 0 ? "CLOSED" : "CLOSE_FAILED";
    }

    @Override
    public String toString() {
        return pluginId + " " + getState() + " registered=" + registered + " failed=" + failed.get()
                + " late=" + late.get() + " durationUs=" + (finished == 0 ? 0 : (finished - started) / 1000)
                + (lastFailure == null ? "" : " last=" + lastFailure);
    }
}

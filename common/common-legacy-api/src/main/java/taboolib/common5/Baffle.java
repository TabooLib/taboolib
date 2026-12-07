package taboolib.common5;

import org.jetbrains.annotations.NotNull;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 冷却工具
 *
 * @author sky
 * @since 2020-10-02 04:35
 */
public abstract class Baffle {

    /**
     * 重置所有数据
     */
    abstract public void resetAll();

    /**
     * 重置个体的执行缓存
     *
     * @param id 个体序号
     */
    abstract public void reset(String id);

    /**
     * 强制个体更新数据
     *
     * @param id 个体序号
     */
    abstract public void next(String id);

    /**
     * 验证个体的执行结果
     *
     * @param id     个体序号
     * @param update 是否更新数据
     * @return 是否运行
     */
    abstract public boolean hasNext(String id, boolean update);

    /**
     * 同 {@link Baffle#next(String)}，个体序号为（*）
     */
    public void reset() {
        reset("*");
    }

    /**
     * 同 {@link Baffle#next(String)}，个体序号为（*）
     */
    public void next() {
        next("*");
    }

    /**
     * 同 {@link Baffle#hasNext(String, boolean)}，个体序号为（*）
     *
     * @return boolean
     */
    public boolean hasNext() {
        return hasNext("*");
    }

    /**
     * 同 {@link Baffle#hasNext(String, boolean)}
     *
     * @param id 序号
     * @return boolean
     */
    public boolean hasNext(String id) {
        return hasNext(id, true);
    }

    /**
     * 按时间阻断
     * 单位：毫秒
     *
     * @param duration 时间数值
     * @param timeUnit 时间单位
     * @return {@link Baffle}
     */
    @NotNull
    public static Baffle of(long duration, TimeUnit timeUnit) {
        return new BaffleTime(timeUnit.toMillis(duration));
    }

    /**
     * 按次阻断（类似 SimpleCounter）
     *
     * @param count 次数
     * @return {@link Baffle}
     */
    @NotNull
    public static Baffle of(int count) {
        return new BaffleCounter(count);
    }

    public static class BaffleTime extends Baffle {

        private final long millis;
        private final Map<String, Long> data = new ConcurrentHashMap<>();
        private final AtomicLong globalTime = new AtomicLong(0L);

        public BaffleTime(long millis) {
            this.millis = millis;
        }

        /**
         * 获取下次执行时间戳，该方法不会刷新数据
         *
         * @param id 个体序号
         * @return long
         */
        public long nextTime(String id) {
            long last = Objects.equals(id, "*") ? globalTime.get() : data.getOrDefault(id, 0L);
            long result = last + millis - System.currentTimeMillis();
            return result >= 0 ? result : 0L;
        }

        @Override
        public void resetAll() {
            data.clear();
            globalTime.set(0L);
        }

        @Override
        public void reset(String id) {
            if (Objects.equals(id, "*")) {
                globalTime.set(0L);
            } else {
                data.remove(id);
            }
        }

        @Override
        public void next(String id) {
            long now = System.currentTimeMillis();
            if (Objects.equals(id, "*")) {
                globalTime.set(now);
            } else {
                data.put(id, now);
            }
        }

        @Override
        public boolean hasNext(String id, boolean update) {
            long now = System.currentTimeMillis();
            if (Objects.equals(id, "*")) {
                if (!update) {
                    return globalTime.get() + millis < now;
                }
                while (true) {
                    long prev = globalTime.get();
                    if (prev + millis >= now) {
                        return false;
                    }
                    if (globalTime.compareAndSet(prev, now)) {
                        return true;
                    }
                }
            }
            if (!update) {
                return data.getOrDefault(id, 0L) + millis < now;
            }
            boolean[] allowed = {false};
            data.compute(id, (k, prev) -> {
                long last = prev != null ? prev : 0L;
                if (last + millis < now) {
                    allowed[0] = true;
                    return now;
                }
                return prev;
            });
            return allowed[0];
        }
    }

    public static class BaffleCounter extends Baffle {

        private final int count;
        private final Map<String, Integer> data = new ConcurrentHashMap<>();
        private final AtomicInteger globalCount = new AtomicInteger();

        public BaffleCounter(int count) {
            this.count = count;
        }

        @Override
        public void resetAll() {
            data.clear();
            globalCount.set(0);
        }

        @Override
        public void reset(String id) {
            if (Objects.equals(id, "*")) {
                globalCount.set(0);
            } else {
                data.remove(id);
            }
        }

        @Override
        public void next(String id) {
            if (Objects.equals(id, "*")) {
                globalCount.getAndIncrement();
            } else {
                data.merge(id, 1, Integer::sum);
            }
        }

        @Override
        public boolean hasNext(String id, boolean update) {
            if (Objects.equals(id, "*")) {
                if (!update) {
                    return globalCount.get() >= count;
                }
                while (true) {
                    int cur = globalCount.get();
                    if (cur < count) {
                        if (globalCount.compareAndSet(cur, cur + 1)) {
                            return false;
                        }
                    } else if (globalCount.compareAndSet(cur, 0)) {
                        return true;
                    }
                }
            }
            if (!update) {
                return data.getOrDefault(id, 0) >= count;
            }
            boolean[] allowed = {false};
            data.compute(id, (k, prev) -> {
                int cur = prev != null ? prev : 0;
                if (cur < count) {
                    allowed[0] = false;
                    return cur + 1;
                }
                allowed[0] = true;
                return 0;
            });
            return allowed[0];
        }
    }
}

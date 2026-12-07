package taboolib.common;

/**
 * 注册到指定 {@link LifeCycle} 阶段按优先级升序执行的延迟任务。
 *
 * @author 坏黑
 * @since 2024/1/26 02:01
 */
public interface LifeCycleTask {

    /**
     * 返回任务执行优先级（升序排列，数值越小越先执行）。
     *
     * @return 优先级数值
     */
    int priority();

    /**
     * 执行生命周期任务逻辑。
     */
    void run();
}

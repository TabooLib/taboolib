package taboolib.common.runtime;

/**
 * 当共享核的上下文敏感入口在未绑定 {@link PluginContext} 的脱栈线程中被调用且无法从调用方类加载器解析时抛出。
 * 设计原则：快速失败并指出精确调用点，绝不静默串用其他插件的 PluginContext。
 */
public class MissingPluginContextException extends IllegalStateException {

    /**
     * 构造上下文缺失异常，并在消息中附带当前线程名与精确调用点提示。
     *
     * @param callSiteHint 触发上下文解析的调用点说明
     */
    public MissingPluginContextException(String callSiteHint) {
        super("No PluginContext bound on thread [" + Thread.currentThread().getName() + "] when invoking context-aware API: " + callSiteHint + ". Ensure the caller class belongs to an active plugin ClassLoader, runs within ScopedContext, or passes PluginContext explicitly.");
    }
}

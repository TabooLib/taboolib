package taboolib.common.runtime;

import org.jetbrains.annotations.NotNull;

/**
 * 类型安全的 {@link PluginContext} 作用域槽位键。
 * 基于对象身份（{@code ==}）判等，彻底消除跨模块字符串键冲突与强制类型转换，
 * 让各上层模块自行管理单插件状态而无需侵入 {@code :common} 微内核接口。
 *
 * @param <T> 槽位存储值类型
 */
public final class ContextKey<T> {

    /** 用于调试与日志输出的可读键名（不参与判等）。 */
    private final String name;

    /**
     * 构造作用域槽位键。
     *
     * @param name 非空可读名称
     */
    private ContextKey(@NotNull String name) {
        if (name.trim().isEmpty()) {
            throw new IllegalArgumentException("ContextKey name must not be blank");
        }
        this.name = name;
    }

    /**
     * 创建新的类型安全作用域槽位键（每次调用产生唯一身份实例）。
     *
     * @param <T>  槽位值类型
     * @param name 可读名称（仅用于诊断展示）
     * @return 新建的 {@link ContextKey} 实例
     */
    @NotNull
    public static <T> ContextKey<T> of(@NotNull String name) {
        return new ContextKey<>(name);
    }

    /**
     * 返回本键的可读名称。
     *
     * @return 键名称
     */
    @NotNull
    public String getName() {
        return name;
    }

    @Override
    public String toString() {
        return "ContextKey(" + name + ")";
    }
}

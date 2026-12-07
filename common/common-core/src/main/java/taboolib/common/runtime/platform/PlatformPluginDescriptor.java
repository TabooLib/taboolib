package taboolib.common.runtime.platform;

import java.util.Collections;
import java.util.List;

/**
 * 平台无关的插件描述元信息（由各平台 {@link PlatformProvider#readPluginDescriptor(java.io.File)} 用各自原生解析器提取），
 * 使 {@code common} 层彻底不耦合 {@code plugin.yml} / {@code bungee.yml} / {@code velocity-plugin.json} / {@code broker.yml} 格式。
 */
public final class PlatformPluginDescriptor {

    /**
     * 插件名称（对应平台描述文件中的 {@code name} / {@code id}）。
     */
    private final String name;

    /**
     * 插件版本号。
     */
    private final String version;

    /**
     * 平台入口主类全限定名。
     */
    private final String mainClass;

    /**
     * 强依赖插件名不可变列表（{@code depend}）。
     */
    private final List<String> depends;

    /**
     * 软依赖插件名不可变列表（{@code softdepend}）。
     */
    private final List<String> softDepends;

    /**
     * 插件简短描述文本（缺省为空串）。
     */
    private final String description;

    /**
     * 构造平台无关插件描述符。
     *
     * @param name        插件名
     * @param version     插件版本号
     * @param mainClass   入口主类全限定名
     * @param depends     强依赖列表（为 {@code null} 时归一化为空列表）
     * @param softDepends 软依赖列表（为 {@code null} 时归一化为空列表）
     * @param description 插件描述（为 {@code null} 时归一化为空串）
     */
    public PlatformPluginDescriptor(String name, String version, String mainClass, List<String> depends, List<String> softDepends, String description) {
        this.name = name;
        this.version = version;
        this.mainClass = mainClass;
        this.depends = depends != null ? Collections.unmodifiableList(depends) : Collections.<String>emptyList();
        this.softDepends = softDepends != null ? Collections.unmodifiableList(softDepends) : Collections.<String>emptyList();
        this.description = description != null ? description : "";
    }

    /**
     * 返回插件名称。
     *
     * @return 插件名
     */
    public String getName() {
        return name;
    }

    /**
     * 返回插件版本号。
     *
     * @return 版本号
     */
    public String getVersion() {
        return version;
    }

    /**
     * 返回插件平台入口主类全限定名。
     *
     * @return 主类全限定名
     */
    public String getMainClass() {
        return mainClass;
    }

    /**
     * 返回插件强依赖名称的不可变列表。
     *
     * @return 强依赖列表
     */
    public List<String> getDepends() {
        return depends;
    }

    /**
     * 返回插件软依赖名称的不可变列表。
     *
     * @return 软依赖列表
     */
    public List<String> getSoftDepends() {
        return softDepends;
    }

    /**
     * 返回插件描述文本。
     *
     * @return 描述文本（非 {@code null}）
     */
    public String getDescription() {
        return description;
    }
}

package taboolib.loader.relocate;

import org.objectweb.asm.commons.Remapper;
import taboolib.loader.ModuleLoader;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * ASM 包前缀映射器：按最长前缀匹配 {@code rules}，同步重映射常量池中的字符串字面量与 JVM 描述符
 * （含 Kotlin {@code @Metadata}），以 {@code !} 开头的转义字符串保持原样。
 */
public final class PackageRemapper extends Remapper {

    /** 按源斜杠前缀长度降序排列的不可变重定位规则列表。 */
    private final List<PrefixRule> rules;

    /**
     * 单条包前缀重定位规则，同时缓存斜杠形式与点分形式以便快速匹配类内部名与字符串字面量。
     */
    public static final class PrefixRule {

        /** 源斜杠包前缀（保证以 {@code "/"} 结尾）。 */
        final String fromSlash;

        /** 目标斜杠包前缀（保证以 {@code "/"} 结尾）。 */
        final String toSlash;

        /** 源点分包前缀（保证以 {@code "."} 结尾）。 */
        final String fromDot;

        /** 目标点分包前缀（保证以 {@code "."} 结尾）。 */
        final String toDot;

        /**
         * 构造包前缀重定位规则（支持点分或斜杠输入）。
         *
         * @param fromPackage 源包前缀
         * @param toPackage   目标包前缀
         */
        public PrefixRule(String fromPackage, String toPackage) {
            this.fromSlash = normalizeSlash(fromPackage);
            this.toSlash = normalizeSlash(toPackage);
            this.fromDot = this.fromSlash.replace('/', '.');
            this.toDot = this.toSlash.replace('/', '.');
        }

        /**
         * 将点分或斜杠包名统一规范化为以 {@code "/"} 结尾的斜杠前缀。
         *
         * @param pkg 原始包名
         * @return 规范化斜杠前缀
         */
        private static String normalizeSlash(String pkg) {
            String s = pkg.replace('.', '/');
            return s.endsWith("/") ? s : s + "/";
        }
    }

    /**
     * 构造包前缀重映射器（内部自动按源前缀长度降序排序以实现最长前缀优先匹配）。
     *
     * @param rules 前缀重定位规则列表
     */
    public PackageRemapper(List<PrefixRule> rules) {
        List<PrefixRule> sorted = new ArrayList<>(rules);
        sorted.sort((a, b) -> Integer.compare(b.fromSlash.length(), a.fromSlash.length()));
        this.rules = Collections.unmodifiableList(sorted);
    }

    /**
     * 使用默认固定 {@code taboolib.deps.*} 映射表创建共享依赖与框架核重映射器（框架核自身 {@code taboolib.*} 保持原包名不动）。
     *
     * @return 默认共享底座重映射器
     */
    public static PackageRemapper forDeps() {
        return forDeps(null);
    }

    /**
     * 使用自定义斜杠映射表（为空时回退 {@link ModuleLoader#DEPS_RELOCATION_MAP}）创建重映射器。
     *
     * @param depsSlashMap 自定义斜杠包前缀映射表（可为 {@code null}）
     * @return 对应的包前缀重映射器
     */
    public static PackageRemapper forDeps(Map<String, String> depsSlashMap) {
        return new PackageRemapper(toRules(depsSlashMap));
    }

    /**
     * 将斜杠映射表转换为 {@link PrefixRule} 列表，为空时回退 {@link ModuleLoader#DEPS_RELOCATION_MAP}。
     *
     * @param depsSlashMap 自定义映射表（可为 {@code null}）
     * @return 规则列表
     */
    private static List<PrefixRule> toRules(Map<String, String> depsSlashMap) {
        Map<String, String> effective = (depsSlashMap != null && !depsSlashMap.isEmpty()) ? depsSlashMap : ModuleLoader.DEPS_RELOCATION_MAP;
        List<PrefixRule> rules = new ArrayList<>(effective.size());
        for (Map.Entry<String, String> entry : effective.entrySet()) {
            rules.add(new PrefixRule(entry.getKey(), entry.getValue()));
        }
        return rules;
    }

    @Override
    public String map(String internalName) {
        if (internalName == null || internalName.isEmpty()) return internalName;
        for (PrefixRule rule : rules) {
            if (internalName.startsWith(rule.fromSlash)) {
                return rule.toSlash + internalName.substring(rule.fromSlash.length());
            }
        }
        return internalName;
    }

    @Override
    public Object mapValue(Object value) {
        return value instanceof String ? remapStringLiteral((String) value) : super.mapValue(value);
    }

    /**
     * 重映射常量池字符串字面量：先尝试替换内嵌的 {@code L...;} 描述符，再按斜杠/点分前缀匹配；以 {@code !} 开头的字面量原样跳过。
     *
     * @param s 原始字符串常量
     * @return 重映射后的字符串
     */
    private String remapStringLiteral(String s) {
        if (s.isEmpty() || s.charAt(0) == '!') return s;
        if (s.indexOf('L') >= 0 && s.indexOf(';') > 0) {
            String remappedDesc = remapDescriptorsInString(s);
            if (!remappedDesc.equals(s)) return remappedDesc;
        }
        for (PrefixRule rule : rules) {
            if (s.startsWith(rule.fromSlash)) return rule.toSlash + s.substring(rule.fromSlash.length());
            if (s.startsWith(rule.fromDot)) return rule.toDot + s.substring(rule.fromDot.length());
        }
        return s;
    }

    /**
     * 扫描并替换字符串中出现的全部 JVM 引用类型描述符（{@code Lpkg/Type;}，典型场景为 Kotlin {@code @Metadata} 签名）。
     *
     * @param s 原始字符串
     * @return 替换后的字符串（无变更时返回原引用）
     */
    private String remapDescriptorsInString(String s) {
        StringBuilder out = null;
        int len = s.length();
        int i = 0;
        while (i < len) {
            int lPos = s.indexOf('L', i);
            int semi = lPos >= 0 ? s.indexOf(';', lPos + 1) : -1;
            if (lPos < 0 || semi < 0) {
                if (out != null) out.append(s, i, len);
                break;
            }
            String candidate = s.substring(lPos + 1, semi);
            if (isInternalNameToken(candidate)) {
                String mapped = map(candidate);
                if (!mapped.equals(candidate)) {
                    if (out == null) out = new StringBuilder(len + 32);
                    out.append(s, i, lPos + 1).append(mapped).append(';');
                    i = semi + 1;
                    continue;
                }
            }
            if (out != null) out.append(s, i, lPos + 1);
            i = lPos + 1;
        }
        return out != null ? out.toString() : s;
    }

    /**
     * 粗筛候选片段是否符合合法的斜杠分隔 JVM 内部类名形态（含 {@code '/'} 且不含空白与描述符定界符）。
     *
     * @param token 介于 {@code 'L'} 与 {@code ';'} 之间的候选文本
     * @return 合法内部类名片段返回 {@code true}
     */
    private static boolean isInternalNameToken(String token) {
        if (token.isEmpty() || token.indexOf('/') < 0) return false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c <= ' ' || c == ';' || c == '[' || c == '(' || c == ')') return false;
        }
        return true;
    }
}

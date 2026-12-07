package taboolib.loader.relocate;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import taboolib.boot.MavenRepository.Artifact;
import taboolib.loader.ModuleLoader;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

/**
 * 纯 JDK 签名的 ASM 9 JAR 重定位器：仅在冷启缓存未命中时由 {@code taboolib.loader.BytecodeRelocator} 按需加载。
 */
public final class JarRelocator {

    /** 工具类禁止实例化。 */
    private JarRelocator() {
    }

    /**
     * 使用默认 {@link ModuleLoader#DEPS_RELOCATION_MAP} 重定位底座依赖 JAR。
     *
     * @param rawJar 原始 JAR 文件
     * @param outJar 输出 JAR 文件
     * @throws IOException 读写或重定位失败时抛出
     */
    public static void relocateDeps(File rawJar, File outJar) throws IOException {
        relocateDeps(rawJar, outJar, null);
    }

    /**
     * 使用指定斜杠映射表（为空时回退默认底座映射）重定位底座依赖 JAR。
     *
     * @param rawJar       原始 JAR 文件
     * @param outJar       输出 JAR 文件
     * @param depsSlashMap 自定义斜杠包前缀映射表（可为 {@code null}）
     * @throws IOException 读写或重定位失败时抛出
     */
    public static void relocateDeps(File rawJar, File outJar, Map<String, String> depsSlashMap) throws IOException {
        remapJar(rawJar, outJar, PackageRemapper.forDeps(depsSlashMap));
    }

    /**
     * 使用默认底座映射表重定位框架核模块 JAR（模块自身 {@code taboolib.*} 包名保持不变）。
     *
     * @param rawJar 原始模块 JAR 文件
     * @param outJar 输出 JAR 文件
     * @throws IOException 读写或重定位失败时抛出
     */
    public static void relocateCore(File rawJar, File outJar) throws IOException {
        relocateDeps(rawJar, outJar, null);
    }

    /**
     * 使用指定斜杠映射表重定位框架核模块 JAR。
     *
     * @param rawJar       原始模块 JAR 文件
     * @param outJar       输出 JAR 文件
     * @param depsSlashMap 自定义斜杠包前缀映射表（可为 {@code null}）
     * @throws IOException 读写或重定位失败时抛出
     */
    public static void relocateCore(File rawJar, File outJar, Map<String, String> depsSlashMap) throws IOException {
        relocateDeps(rawJar, outJar, depsSlashMap);
    }

    /**
     * 按成对排列的自定义前缀列表重定位 JAR（供运行期按需三方依赖使用）。
     *
     * @param rawJar      原始 JAR 文件
     * @param outJar      输出 JAR 文件
     * @param prefixPairs 非空且偶数长度的前缀对列表（{@code [from1, to1, ...]}）
     * @throws IOException              读写或重定位失败时抛出
     * @throws IllegalArgumentException {@code prefixPairs} 为空或长度为奇数时抛出
     */
    public static void relocatePrefixPairs(File rawJar, File outJar, List<String> prefixPairs) throws IOException {
        if (prefixPairs == null || prefixPairs.isEmpty() || prefixPairs.size() % 2 != 0) {
            throw new IllegalArgumentException("prefixPairs must be non-empty with even length");
        }
        List<PackageRemapper.PrefixRule> rules = new ArrayList<>(prefixPairs.size() / 2);
        for (int i = 0; i + 1 < prefixPairs.size(); i += 2) {
            String from = normalizeRulePrefix(prefixPairs.get(i));
            String to = normalizeRulePrefix(prefixPairs.get(i + 1));
            if (!from.isEmpty() && !to.isEmpty()) {
                rules.add(new PackageRemapper.PrefixRule(from, to));
            }
        }
        remapJar(rawJar, outJar, new PackageRemapper(rules));
    }

    /**
     * 单遍扫描完成 ASM 9 包名重定位、签名剥离、Multi-Release 保留与 {@code META-INF/services} 同步重映射并原子落盘。
     *
     * @param inputJar  原始输入 JAR 文件
     * @param outputJar 目标输出 JAR 文件
     * @param remapper  ASM 重映射器（为 {@code null} 时按原样拷贝条目）
     * @throws IOException 读写、重映射或原子移动失败时抛出
     */
    public static void remapJar(File inputJar, File outputJar, Remapper remapper) throws IOException {
        if (outputJar.getParentFile() != null) {
            outputJar.getParentFile().mkdirs();
        }
        File tmpOut = new File(outputJar.getParentFile(), outputJar.getName() + "." + UUID.randomUUID() + ".part");
        Set<String> written = new HashSet<>();
        try {
            try (JarFile jar = new JarFile(inputJar); JarOutputStream out = new JarOutputStream(new BufferedOutputStream(new FileOutputStream(tmpOut)))) {
                Enumeration<JarEntry> entries = jar.entries();
                byte[] buf = new byte[8192];
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || (remapper != null && isSignatureFile(name))) {
                        continue;
                    }
                    if (name.endsWith(".class")) {
                        String mrPrefix = ModuleLoader.extractMultiReleasePrefix(name);
                        String internalName = name.substring(mrPrefix.length(), name.length() - 6);
                        String mappedName = remapper != null ? remapper.map(internalName) : internalName;
                        String targetEntry = mrPrefix + mappedName + ".class";
                        if (written.add(targetEntry)) {
                            byte[] content = readAll(jar.getInputStream(entry), buf);
                            out.putNextEntry(new JarEntry(targetEntry));
                            out.write(remapClass(content, remapper));
                            out.closeEntry();
                        }
                    } else if (remapper != null && name.startsWith("META-INF/services/") && name.length() > "META-INF/services/".length()) {
                        String serviceName = name.substring("META-INF/services/".length());
                        String targetEntry = "META-INF/services/" + remapper.map(serviceName.replace('.', '/')).replace('/', '.');
                        if (written.add(targetEntry)) {
                            String body = new String(readAll(jar.getInputStream(entry), buf), StandardCharsets.UTF_8);
                            StringBuilder sb = new StringBuilder();
                            for (String line : body.split("\r?\n")) {
                                String trimmed = line.trim();
                                sb.append(trimmed.isEmpty() || trimmed.startsWith("#") ? line : remapper.map(trimmed.replace('.', '/')).replace('/', '.')).append('\n');
                            }
                            out.putNextEntry(new JarEntry(targetEntry));
                            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                            out.closeEntry();
                        }
                    } else if (written.add(name)) {
                        byte[] content = readAll(jar.getInputStream(entry), buf);
                        out.putNextEntry(new JarEntry(name));
                        out.write(content);
                        out.closeEntry();
                    }
                }
            }
            Artifact.atomicMove(tmpOut, outputJar);
        } finally {
            if (tmpOut.exists()) {
                tmpOut.delete();
            }
        }
    }

    /**
     * 使用指定 {@link Remapper} 重写单个 {@code .class} 文件的字节码。
     *
     * @param classBytes 原始类字节码
     * @param remapper   ASM 重映射器（为 {@code null} 时原样返回）
     * @return 重映射后的类字节码
     */
    public static byte[] remapClass(byte[] classBytes, Remapper remapper) {
        if (remapper == null) return classBytes;
        ClassReader reader = new ClassReader(classBytes);
        ClassWriter writer = new ClassWriter(0);
        reader.accept(new ClassRemapper(writer, remapper), 0);
        return writer.toByteArray();
    }

    /**
     * 判断 JAR 条目是否为数字签名相关文件（{@code META-INF/*.SF|.DSA|.RSA|.EC}），重定位后必须剥离以免签名校验失效。
     *
     * @param entryName JAR 条目路径
     * @return 属于签名文件时返回 {@code true}
     */
    private static boolean isSignatureFile(String entryName) {
        if (!entryName.startsWith("META-INF/")) return false;
        String upper = entryName.toUpperCase(Locale.ROOT);
        return upper.endsWith(".SF") || upper.endsWith(".DSA") || upper.endsWith(".RSA") || upper.endsWith(".EC");
    }

    /**
     * 借助复用缓冲区完整读取并关闭输入流。
     *
     * @param in  输入流
     * @param buf 复用字节缓冲区
     * @return 读取到的完整字节数组
     * @throws IOException 读取失败时抛出
     */
    private static byte[] readAll(InputStream in, byte[] buf) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int len;
            while ((len = stream.read(buf)) != -1) out.write(buf, 0, len);
            return out.toByteArray();
        }
    }

    /**
     * 规范化自定义前缀规则：去除空白、前导转义符 {@code !} 及末尾多余的 {@code .} / {@code /}。
     *
     * @param s 原始前缀字符串
     * @return 规范化前缀（输入为空时返回空串）
     */
    private static String normalizeRulePrefix(String s) {
        if (s == null) return "";
        String trimmed = s.trim();
        if (trimmed.startsWith("!")) trimmed = trimmed.substring(1);
        while (trimmed.endsWith(".") || trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}

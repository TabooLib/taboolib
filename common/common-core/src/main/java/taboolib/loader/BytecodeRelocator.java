package taboolib.loader;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 字节码重定位入口：冷启缓存未命中时按需加载 ASM 9 环境并委托 {@code taboolib.loader.relocate.JarRelocator} 执行改写；
 * 温启动命中磁盘缓存时零触发、零加载 ASM。
 */
final class BytecodeRelocator implements AutoCloseable {

    /** 原生 OW2 ASM 包前缀。 */
    private static final String ASM_PKG_DOT = "org.objectweb.asm.";

    /** 隔离加载的 ASM 9 JAR 重定位实现类名。 */
    private static final String JAR_RELOCATOR_CLASS = ModuleLoader.ROOT_PACKAGE + ".loader.relocate.JarRelocator";

    /** 仅当宿主环境缺少 ASM 9 时创建的临时类加载器（关闭后立即回收）；复用当前加载器时为 {@code null}。 */
    private final URLClassLoader ephemeralLoader;

    /** 已加载的 {@code JarRelocator} 静态入口类。 */
    private final Class<?> relocatorClass;

    /**
     * 构造字节码重定位入口句柄。
     *
     * @param ephemeralLoader 临时隔离类加载器（复用当前类加载器时为 {@code null}）
     * @param relocatorClass  已解析的 {@code JarRelocator} 类对象
     */
    private BytecodeRelocator(URLClassLoader ephemeralLoader, Class<?> relocatorClass) {
        this.ephemeralLoader = ephemeralLoader;
        this.relocatorClass = relocatorClass;
    }

    /**
     * 延迟初始化并复用槽位中的 {@link BytecodeRelocator} 实例。
     *
     * @param holder     单元素复用槽位
     * @param depRawJars 已拉取的底座原始 JAR 映射（用于优先复用 ASM JAR）
     * @param config     模块加载配置
     * @return 可用的重定位器实例
     * @throws IOException 初始化 ASM 9 环境失败时抛出
     */
    static BytecodeRelocator ensure(BytecodeRelocator[] holder, Map<String, File> depRawJars, ModuleLoader.Config config) throws IOException {
        if (holder[0] == null) {
            holder[0] = open(depRawJars, config);
        }
        return holder[0];
    }

    /**
     * 打开重定位器：优先检测当前类加载器是否已自带 ASM 9，否则创建临时 {@link RelocatorClassLoader} 加载 {@code asm} / {@code asm-commons} 与自身 JAR。
     *
     * @param depRawJars 已拉取的底座原始 JAR 映射
     * @param config     模块加载配置
     * @return 新建的重定位器句柄
     * @throws IOException 缺少 ASM 构件或初始化失败时抛出
     */
    static BytecodeRelocator open(Map<String, File> depRawJars, ModuleLoader.Config config) throws IOException {
        ClassLoader selfCl = BytecodeRelocator.class.getClassLoader();
        try {
            if (hasAsm9(selfCl)) {
                try {
                    return new BytecodeRelocator(null, Class.forName(JAR_RELOCATOR_CLASS, true, selfCl));
                } catch (ClassNotFoundException ignored) {
                }
            }
            List<URL> urls = new ArrayList<>(3);
            if (!hasAsm9(selfCl)) {
                urls.add(findOrResolveAsmJar(depRawJars, "asm", config).toURI().toURL());
                urls.add(findOrResolveAsmJar(depRawJars, "asm-commons", config).toURI().toURL());
            }
            URL selfLoc = BytecodeRelocator.class.getProtectionDomain().getCodeSource().getLocation();
            if (selfLoc != null) {
                urls.add(selfLoc);
            }

            RelocatorClassLoader cl = new RelocatorClassLoader(urls.toArray(new URL[0]), selfCl, ModuleLoader.ROOT_PACKAGE + ".loader.relocate.");
            try {
                return new BytecodeRelocator(cl, Class.forName(JAR_RELOCATOR_CLASS, true, cl));
            } catch (Throwable ex) {
                cl.close();
                throw ex;
            }
        } catch (IOException ex) {
            throw ex;
        } catch (Throwable ex) {
            throw new IOException("Failed to initialize ASM 9 JarRelocator", ex);
        }
    }

    /**
     * 重定位底座依赖 JAR。
     *
     * @param raw          原始 JAR 文件
     * @param out          重定位输出 JAR 文件
     * @param depsSlashMap 斜杠包前缀重定位表
     * @throws IOException 重定位失败时抛出
     */
    void relocateDeps(File raw, File out, Map<String, String> depsSlashMap) throws IOException {
        invoke("relocateDeps", new Class<?>[]{File.class, File.class, Map.class}, raw, out, depsSlashMap);
    }

    /**
     * 重定位框架核模块 JAR。
     *
     * @param raw          原始模块 JAR 文件
     * @param out          重定位输出 JAR 文件
     * @param depsSlashMap 斜杠包前缀重定位表
     * @throws IOException 重定位失败时抛出
     */
    void relocateCore(File raw, File out, Map<String, String> depsSlashMap) throws IOException {
        invoke("relocateCore", new Class<?>[]{File.class, File.class, Map.class}, raw, out, depsSlashMap);
    }

    /**
     * 按自定义成对前缀规则重定位任意三方 JAR。
     *
     * @param raw         原始 JAR 文件
     * @param out         重定位输出 JAR 文件
     * @param prefixPairs 成对排列的前缀列表（{@code [from1, to1, ...]}）
     * @throws IOException 重定位失败时抛出
     */
    void relocatePrefixPairs(File raw, File out, List<String> prefixPairs) throws IOException {
        invoke("relocatePrefixPairs", new Class<?>[]{File.class, File.class, List.class}, raw, out, prefixPairs);
    }

    /**
     * 经反射调用隔离加载的 {@code JarRelocator} 静态方法，并还原底层原始异常类型。
     *
     * @param name  方法名
     * @param types 参数类型列表
     * @param args  实参列表
     * @throws IOException 目标方法抛出 {@link IOException} 或反射调用失败时抛出
     */
    private void invoke(String name, Class<?>[] types, Object... args) throws IOException {
        try {
            relocatorClass.getMethod(name, types).invoke(null, args);
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IOException("Relocation invocation failed: " + name, cause);
        } catch (Throwable ex) {
            throw new IOException("Relocation reflection failed: " + name, ex);
        }
    }

    /**
     * 关闭并释放临时 ASM 9 类加载器（若存在）。
     */
    @Override
    public void close() {
        if (ephemeralLoader != null) {
            try {
                ephemeralLoader.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 探测目标类加载器是否已可见 ASM 9（含 {@code Opcodes.ASM9} 与 {@code ClassRemapper}）。
     *
     * @param cl 待探测类加载器
     * @return 可用时返回 {@code true}
     */
    private static boolean hasAsm9(ClassLoader cl) {
        try {
            Class.forName(ASM_PKG_DOT + "Opcodes", false, cl).getField("ASM9");
            Class.forName(ASM_PKG_DOT + "commons.ClassRemapper", false, cl);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 优先从本次已下载的底座原始 JAR 中定位指定 ASM 构件，未命中时通过 {@link ModuleLoader#resolveDepArtifact} 拉取。
     *
     * @param depRawJars 已拉取的底座原始 JAR 映射
     * @param artifact   ASM 构件名（如 {@code asm} 或 {@code asm-commons}）
     * @param config     模块加载配置
     * @return 本地 ASM JAR 文件
     * @throws IOException 无法找到或拉取指定构件时抛出
     */
    private static File findOrResolveAsmJar(Map<String, File> depRawJars, String artifact, ModuleLoader.Config config) throws IOException {
        if (depRawJars != null) {
            File provided = depRawJars.get(artifact);
            if (provided != null && provided.isFile()) {
                return provided;
            }
        }
        for (String[] dep : ModuleLoader.BOOTSTRAP_DEPS) {
            if (artifact.equals(dep[1]) || artifact.equals(dep[0] + ":" + dep[1])) {
                if (depRawJars != null) {
                    File provided = depRawJars.get(dep[0] + ":" + dep[1]);
                    if (provided != null && provided.isFile()) {
                        return provided;
                    }
                }
                return ModuleLoader.resolveDepArtifact(dep, config);
            }
        }
        throw new IOException("Missing bootstrap ASM artifact: " + artifact);
    }

    /**
     * 子优先加载 {@code org.objectweb.asm.*} 与 {@code taboolib.loader.relocate.*} 的临时隔离类加载器，
     * 避免与服务端自带的低版本 ASM 冲突。
     */
    private static final class RelocatorClassLoader extends URLClassLoader {

        /** 需要子优先加载的重定位实现包前缀。 */
        private final String relocatePackageDot;

        /**
         * 构造临时隔离类加载器。
         *
         * @param urls               包含 ASM 9 与 {@code common-core} 自身的 URL 列表
         * @param parent             父加载器
         * @param relocatePackageDot 重定位实现包前缀（以点结尾）
         */
        RelocatorClassLoader(URL[] urls, ClassLoader parent, String relocatePackageDot) {
            super(urls, parent);
            this.relocatePackageDot = relocatePackageDot;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c != null) return c;
                if (name.startsWith(ASM_PKG_DOT) || name.startsWith(relocatePackageDot)) {
                    try {
                        c = findClass(name);
                        if (resolve) resolveClass(c);
                        return c;
                    } catch (ClassNotFoundException ignored) {
                    }
                }
                return super.loadClass(name, resolve);
            }
        }
    }
}

package taboolib.boot;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯 JDK 8+、零外部依赖的 Maven 构件解析器与并发下载器（线程安全，建议复用实例以共享缓存）。
 * <ul>
 *     <li>下载：内存校验快路径 + 跨插件副本进程内锁 + 跨进程 {@link FileLock}，临时文件经 SHA-1 校验后原子替换。</li>
 *     <li>POM：BFS 最短路径仲裁、parent 链继承、{@code dependencyManagement} / BOM import、relocation、版本范围、路径级 exclusions。</li>
 *     <li>网络：多仓库回退、{@code file://}、跨协议重定向、{@code text/html} 劫持拦截、SNAPSHOT 元数据与离线回退、XXE 防护。</li>
 * </ul>
 */
public final class MavenRepository {

    /** 跨插件副本共享文件下载锁的命名空间名（挂在 {@link ClassLoaderBridge#sharedMap(String)} 下）。 */
    private static final String LOCKS_NAMESPACE = "locks";

    /** POM 属性占位符 {@code ${key}} 匹配正则。 */
    private static final Pattern PROP = Pattern.compile("\\$\\{([^}]+)}");

    /** 40 位十六进制 SHA-1 摘要校验正则。 */
    private static final Pattern SHA1_HEX = Pattern.compile("[0-9a-fA-F]{40}");

    /** 实际产物扩展名为 {@code .jar} 的常见 {@code <type>}。 */
    private static final Set<String> JAR_TYPES = new HashSet<>(Arrays.asList("jar", "bundle", "maven-plugin", "eclipse-plugin", "orbit", "hk2-jar"));

    /** 叶子非 POM 构件缺失 {@code .pom} 描述符时的哨兵缓存值。 */
    private static final Pom EMPTY_POM = new Pom("jar", Collections.emptyMap(), Collections.emptyList(), null);

    /** 构件并发下载守护线程池。 */
    private static final ThreadPoolExecutor POOL = createPool();

    /** 本地 Maven 2 布局缓存根目录。 */
    private final File localDir;

    /** 按优先级回退的远程仓库 URL 列表（已去除末尾斜杠）。 */
    private final List<String> repos;

    /** 单次 HTTP 连接与读取超时时间（毫秒）。 */
    private final int timeoutMs;

    /** 本实例生命周期内已完成 SHA-1 校验的相对路径快路径集合。 */
    private final Set<String> verified = ConcurrentHashMap.newKeySet();

    /** 原始 POM XML 字节缓存（按 {@code group:name:version} 索引）。 */
    private final Map<String, byte[]> rawPoms = new ConcurrentHashMap<>();

    /** 已解析的有效 POM 缓存（按 {@code group:name:version} 索引）。 */
    private final Map<String, Pom> poms = new ConcurrentHashMap<>();

    /** 构件可用版本列表缓存（按 {@code group:name} 索引，供版本范围解析复用）。 */
    private final Map<String, List<String>> versionLists = new ConcurrentHashMap<>();

    /**
     * 使用默认 10 秒超时构造 Maven 构件解析器。
     *
     * @param localDir     本地缓存目录（Maven 2 布局）
     * @param repositories 远程或 {@code file://} 仓库列表，按顺序回退
     */
    public MavenRepository(File localDir, List<String> repositories) {
        this(localDir, repositories, 10_000);
    }

    /**
     * 构造 Maven 构件解析器。
     *
     * @param localDir     本地缓存目录（Maven 2 布局）
     * @param repositories 远程或 {@code file://} 仓库，按顺序回退
     * @param timeoutMs    连接与读取超时（毫秒）
     */
    public MavenRepository(File localDir, List<String> repositories, int timeoutMs) {
        this.localDir = Objects.requireNonNull(localDir, "localDir");
        List<String> list = new ArrayList<>();
        for (String r : Objects.requireNonNull(repositories, "repositories")) {
            String s = r.trim().replaceAll("/+$", "");
            if (!s.isEmpty()) {
                list.add(s);
            }
        }
        if (list.isEmpty()) {
            throw new IllegalArgumentException("Repository required");
        }
        this.repos = Collections.unmodifiableList(list);
        this.timeoutMs = timeoutMs;
    }

    /**
     * 拉取并校验单个构件（不解析传递依赖）；本地缓存校验通过时零网络请求。
     *
     * @param ore 目标构件坐标
     * @return 本地缓存文件路径
     * @throws IOException 下载或校验失败时抛出
     */
    public File fetch(Artifact ore) throws IOException {
        return fetch(ore, ore.ext);
    }

    /**
     * 解析根构件及其传递依赖并并发拉取（不附加全局排除规则）。
     *
     * @param roots 根构件集合
     * @return 按 BFS 发现顺序排列的构件与本地文件映射
     * @throws IOException 解析或下载失败时抛出
     */
    public Map<Artifact, File> resolve(Collection<Artifact> roots) throws IOException {
        return resolve(roots, Collections.emptySet());
    }

    /**
     * 解析根构件及其 {@code compile} / {@code runtime} 非 optional 传递依赖并并发拉取（聚合 POM 不出现在结果中）。
     *
     * @param roots          根构件集合
     * @param globalExcludes 排除规则：{@code group:name}、{@code group:*}、{@code *:name}、{@code *:*}
     * @return 按 BFS 发现顺序排列的构件与本地文件
     * @throws IOException 解析、版本冲突无法解析或下载失败时抛出
     */
    public Map<Artifact, File> resolve(Collection<Artifact> roots, Set<String> globalExcludes) throws IOException {
        Map<String, Artifact> selected = new LinkedHashMap<>();
        Map<String, List<Set<String>>> seenEx = new HashMap<>();
        Set<String> nonArtifact = new HashSet<>();
        Queue<Map.Entry<Artifact, Set<String>>> queue = new ArrayDeque<>();

        for (Artifact root : roots) {
            if (!excluded(root.group, root.name, globalExcludes)) {
                enqueue(resolveVersionSpec(root), globalExcludes, selected, seenEx, queue);
            }
        }

        while (!queue.isEmpty()) {
            Map.Entry<Artifact, Set<String>> cur = queue.poll();
            Artifact ore = cur.getKey();
            Set<String> ex = cur.getValue();
            // 仅叶子非 pom 构件允许缺失自身 .pom（裸 JAR）；显式 @pom 必须存在
            Pom pom = loadEffectivePom(ore, new HashSet<>(), !"pom".equals(ore.ext));

            if (pom.relocation != null) {
                Artifact target = followRelocation(ore, pom.relocation, 0);
                selected.remove(ore.key());
                seenEx.remove(ore.key());
                if (!excluded(target.group, target.name, ex)) {
                    enqueue(target, ex, selected, seenEx, queue);
                }
                continue;
            }
            if ("pom".equals(ore.ext) || ("pom".equals(pom.packaging) && ore.classifier == null)) {
                nonArtifact.add(ore.key());
            }

            for (Dep d : pom.deps) {
                if (d.optional || (!d.scope.isEmpty() && !"compile".equals(d.scope) && !"runtime".equals(d.scope)) || excluded(d.group, d.name, ex)) {
                    continue;
                }
                String depKey = Artifact.key(d.group, d.name, d.ext, d.classifier);
                Set<String> nextEx = d.excludes.isEmpty() ? ex : union(ex, d.excludes);
                Artifact existing = selected.get(depKey);
                if (existing != null) {
                    // 版本已被更短/更早路径锁定，仍需以当前路径的排除集继续探索其子树
                    enqueue(existing, nextEx, selected, seenEx, queue);
                    continue;
                }
                if (d.version == null || d.version.isEmpty() || d.version.contains("${")) {
                    throw new IOException("Unresolved version: " + depKey + " in " + ore);
                }
                enqueue(resolveVersionSpec(new Artifact(d.group, d.name, d.version, d.classifier, d.ext)), nextEx, selected, seenEx, queue);
            }
        }

        Map<Artifact, Future<File>> futures = new LinkedHashMap<>();
        for (Map.Entry<String, Artifact> e : selected.entrySet()) {
            if (!nonArtifact.contains(e.getKey())) {
                Artifact ore = e.getValue();
                futures.put(ore, POOL.submit(() -> fetch(ore)));
            }
        }
        Map<Artifact, File> out = new LinkedHashMap<>(futures.size());
        for (Map.Entry<Artifact, Future<File>> e : futures.entrySet()) {
            try {
                out.put(e.getKey(), e.getValue().get());
            } catch (Exception ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                if (cause instanceof IOException) {
                    throw (IOException) cause;
                }
                throw new IOException("Fetch failed: " + e.getKey(), cause);
            }
        }
        return out;
    }

    /**
     * 入队并剪枝：首次到达某冲突键时锁定版本；之后仅保留互不覆盖的排除集前沿，
     * 剪除已被更宽松路径完全覆盖的状态，保证菱形依赖的排除语义精确。
     *
     * @param ore      待入队构件
     * @param ex       当前传播路径的排除规则集
     * @param selected 冲突键到已锁定构件版本的映射
     * @param seenEx   冲突键到前沿排除集列表的映射
     * @param queue    BFS 待展开队列
     */
    private static void enqueue(Artifact ore, Set<String> ex, Map<String, Artifact> selected, Map<String, List<Set<String>>> seenEx, Queue<Map.Entry<Artifact, Set<String>>> queue) {
        String key = ore.key();
        selected.putIfAbsent(key, ore);
        List<Set<String>> states = seenEx.computeIfAbsent(key, k -> new ArrayList<>());
        for (Set<String> prev : states) {
            if (isAtLeastAsPermissive(prev, ex)) {
                return;
            }
        }
        states.removeIf(prev -> isAtLeastAsPermissive(ex, prev));
        states.add(ex);
        queue.add(new AbstractMap.SimpleImmutableEntry<>(selected.get(key), ex));
    }

    // ---- 下载、文件锁、SHA-1 校验与 SNAPSHOT ----

    /**
     * 按扩展名拉取构件；对 {@code -SNAPSHOT} 依次尝试远端时间戳元数据、无时间戳快照及本地最新有效缓存。
     *
     * @param o   目标构件坐标
     * @param ext 实际下载的文件扩展名（如 {@code jar} 或 {@code pom}）
     * @return 本地缓存文件
     * @throws IOException 所有仓库与离线回退均失败时抛出
     */
    private File fetch(Artifact o, String ext) throws IOException {
        if (!o.isSnapshot()) {
            return fetchPath(o.path(o.version, ext), repos);
        }
        IOException last = null;
        // 1. 各仓库 maven-metadata.xml 解析时间戳快照版本
        for (String repo : repos) {
            try {
                String resolved = resolveSnapshot(repo, o, ext);
                if (resolved != null) {
                    return fetchPath(o.path(resolved, ext), Collections.singletonList(repo));
                }
            } catch (IOException e) {
                last = e;
            }
        }
        // 2. 直接拉取未带时间戳的 -SNAPSHOT 构件
        try {
            return fetchPath(o.path(o.version, ext), repos);
        } catch (IOException e) {
            last = e;
        }
        // 3. 回退本地已校验的最新快照
        File fallback = latestLocalSnapshot(o, ext);
        if (fallback != null) {
            return fallback;
        }
        throw last;
    }

    /**
     * 按相对路径拉取：内存快路径 -> 跨插件副本进程内锁 -> 跨进程 {@link FileLock}。
     *
     * @param relPath    Maven 2 布局相对路径
     * @param candidates 按顺序尝试的仓库 URL 列表
     * @return 本地校验通过的缓存文件
     * @throws IOException 所有候选仓库拉取均失败时抛出
     */
    private File fetchPath(String relPath, List<String> candidates) throws IOException {
        File local = new File(localDir, relPath);
        if (verified.contains(relPath) && local.isFile()) {
            return local;
        }
        // 已发布的文件和摘要可直接验证；只有需要修复缓存时才解析跨加载器锁键。
        try {
            if (isValid(local)) {
                verified.add(relPath);
                return local;
            }
        } catch (IOException ignored) {
            // 并发替换文件时可能读取失败，持锁后重新检查。
        }
        String lockKey;
        try {
            lockKey = local.getCanonicalPath();
        } catch (IOException e) {
            lockKey = local.getAbsolutePath();
        }
        // 锁表挂在 ClassLoaderBridge 共享根键下，同 JVM 内多个 MavenRepository 副本互斥下载同一文件
        Object lock = ClassLoaderBridge.sharedMap(LOCKS_NAMESPACE).computeIfAbsent(lockKey, k -> new Object());
        synchronized (lock) {
            if (isValid(local)) {
                verified.add(relPath);
                return local;
            }
            File parent = local.getParentFile();
            Artifact.mkdirs(parent);
            try (FileChannel ch = FileChannel.open(new File(parent, local.getName() + ".lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock ignored = ch.lock()) {
                if (isValid(local)) {
                    verified.add(relPath);
                    return local;
                }
                // 本地文件已存在但缺少 .sha1（如 Paper 在 libraries/ 下预置并持锁打开的同名依赖）：
                // 校验摘要一致时直接补写 .sha1 复用原文件，避免 Windows 上覆写被锁文件抛出 FileSystemException。
                String existingSha1 = (local.isFile() && local.length() > 0) ? Artifact.sha1(local) : null;
                IOException last = null;
                boolean allNotFound = true;
                for (String repo : candidates) {
                    File tmp = new File(parent, local.getName() + ".part." + Thread.currentThread().getId() + "." + System.nanoTime());
                    String url = repo + "/" + relPath;
                    try {
                        String expected = null;
                        if (existingSha1 != null) {
                            expected = fetchOptionalSha1(url + ".sha1");
                            if (expected != null && expected.equals(existingSha1)) {
                                Files.write(new File(local.getPath() + ".sha1").toPath(), existingSha1.getBytes(StandardCharsets.UTF_8));
                                verified.add(relPath);
                                return local;
                            }
                        }
                        download(url, tmp);
                        String actual = Artifact.sha1(tmp);
                        if (existingSha1 == null) {
                            expected = fetchOptionalSha1(url + ".sha1");
                        }
                        if (expected != null && !expected.equals(actual)) {
                            throw new IOException("SHA-1 mismatch: " + url);
                        }
                        if (existingSha1 == null || !existingSha1.equals(actual)) {
                            Artifact.atomicMove(tmp, local);
                        }
                        Files.write(new File(local.getPath() + ".sha1").toPath(), actual.getBytes(StandardCharsets.UTF_8));
                        verified.add(relPath);
                        return local;
                    } catch (FileNotFoundException e) {
                        last = e;
                    } catch (IOException e) {
                        allNotFound = false;
                        last = e;
                    } finally {
                        tmp.delete();
                    }
                }
                if (allNotFound && last != null) {
                    throw last;
                }
                throw new IOException("Fetch failed: " + relPath, last);
            }
        }
    }

    /**
     * 将远程 URL 流式下载到临时文件。
     *
     * @param url 完整下载地址
     * @param tmp 目标临时文件
     * @throws IOException 下载失败或资源不存在时抛出
     */
    private void download(String url, File tmp) throws IOException {
        URLConnection conn = open(url, false);
        try (InputStream in = conn.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
            Artifact.copy(in, out);
        } catch (NoSuchFileException e) {
            throw new FileNotFoundException(url);
        } finally {
            disconnect(conn);
        }
    }

    /**
     * 读取远程 UTF-8 文本；{@code allowMissing} 为 {@code true} 时缺失返回 {@code null}。
     *
     * @param url          完整请求地址
     * @param allowMissing 是否允许 403/404/410 返回 {@code null}
     * @return 响应文本或 {@code null}
     * @throws IOException 请求失败或资源不存在（当 {@code allowMissing=false}）时抛出
     */
    private String httpText(String url, boolean allowMissing) throws IOException {
        URLConnection conn = open(url, allowMissing);
        if (conn == null) {
            return null;
        }
        try (InputStream in = conn.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Artifact.copy(in, out);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (FileNotFoundException | NoSuchFileException e) {
            if (allowMissing) {
                return null;
            }
            throw new FileNotFoundException(url);
        } finally {
            disconnect(conn);
        }
    }

    /**
     * 若连接为 {@link HttpURLConnection} 则显式断开，释放底层连接资源。
     *
     * @param conn 待释放连接
     */
    private static void disconnect(URLConnection conn) {
        if (conn instanceof HttpURLConnection) {
            ((HttpURLConnection) conn).disconnect();
        }
    }

    /**
     * 读取可选 {@code .sha1}：403/404/410 或空内容返回 {@code null}；
     * 5xx、网络异常或格式非法则抛出，拒绝静默放行损坏响应。
     *
     * @param url {@code .sha1} 文件地址
     * @return 40 位小写十六进制 SHA-1 摘要，缺失时返回 {@code null}
     * @throws IOException 网络错误、服务端 5xx 或摘要格式非法时抛出
     */
    private String fetchOptionalSha1(String url) throws IOException {
        String raw = httpText(url, true);
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String token = raw.trim().split("\\s+")[0].toLowerCase(Locale.ROOT);
        if (!SHA1_HEX.matcher(token).matches()) {
            throw new IOException("Invalid SHA-1: " + url);
        }
        return token;
    }

    /**
     * 校验本地缓存文件是否非空且与其伴生 {@code .sha1} 文件摘要一致。
     *
     * @param f 待校验的本地缓存文件
     * @return 校验通过返回 {@code true}
     * @throws IOException 读取文件或摘要失败时抛出
     */
    private boolean isValid(File f) throws IOException {
        File sha = new File(f.getPath() + ".sha1");
        if (!f.isFile() || f.length() == 0 || !sha.isFile()) {
            return false;
        }
        String exp = new String(Files.readAllBytes(sha.toPath()), StandardCharsets.UTF_8).trim().split("\\s+")[0];
        return SHA1_HEX.matcher(exp).matches() && exp.equalsIgnoreCase(Artifact.sha1(f));
    }

    /**
     * 解析快照 {@code maven-metadata.xml}：优先精确 {@code snapshotVersion}，其次全局时间戳。
     *
     * @param repo 目标仓库根 URL
     * @param o    快照构件坐标
     * @param ext  产物扩展名
     * @return 带时间戳的实际版本号，元数据缺失时返回 {@code null}
     * @throws IOException 网络错误或 XML 非法时抛出
     */
    private String resolveSnapshot(String repo, Artifact o, String ext) throws IOException {
        String xml = httpText(repo + "/" + o.versionDir() + "/maven-metadata.xml", true);
        if (xml == null) {
            return null;
        }
        Document doc = parseXml(xml.getBytes(StandardCharsets.UTF_8));
        NodeList svs = doc.getElementsByTagName("snapshotVersion");
        for (int i = 0; i < svs.getLength(); i++) {
            Element e = (Element) svs.item(i);
            String value = text(e, "value");
            if (value != null && ext.equals(text(e, "extension")) && Objects.equals(o.classifier, text(e, "classifier"))) {
                return value;
            }
        }
        NodeList snaps = doc.getElementsByTagName("snapshot");
        if (snaps.getLength() > 0) {
            Element e = (Element) snaps.item(0);
            String ts = text(e, "timestamp");
            String bn = text(e, "buildNumber");
            if (ts != null && bn != null) {
                return snapshotBase(o.version) + ts + "-" + bn;
            }
        }
        return null;
    }

    /**
     * 离线回退：按精确时间戳与分类器匹配本地缓存，避免 {@code -sources} / {@code -javadoc} 误充主构件。
     *
     * @param o   快照构件坐标
     * @param ext 产物扩展名
     * @return 最新且通过 SHA-1 校验的本地快照文件，无匹配时返回 {@code null}
     * @throws IOException 校验本地文件失败时抛出
     */
    private File latestLocalSnapshot(Artifact o, String ext) throws IOException {
        File[] files = new File(localDir, o.versionDir()).listFiles();
        if (files == null) {
            return null;
        }
        String cls = o.classifier != null && !"pom".equals(ext) ? "-" + o.classifier : "";
        Pattern exact = Pattern.compile(Pattern.quote(o.name + "-" + snapshotBase(o.version)) + "(?:SNAPSHOT|\\d{8}\\.\\d{6}-\\d+)" + Pattern.quote(cls + "." + ext));
        File best = null;
        for (File f : files) {
            if (exact.matcher(f.getName()).matches() && isValid(f) && (best == null || f.getName().compareTo(best.getName()) > 0)) {
                best = f;
            }
        }
        return best;
    }

    /**
     * 去掉末尾 {@code SNAPSHOT}（保留连字符）。
     *
     * @param version 以 {@code -SNAPSHOT} 结尾的版本号
     * @return 去除 {@code SNAPSHOT} 后的基础前缀（如 {@code 1.0.0-}）
     */
    private static String snapshotBase(String version) {
        return version.substring(0, version.length() - 8);
    }

    // ---- 版本范围（[1.0.0] 单点锁定 & [1.0,2.0) 区间） ----

    /**
     * 解析构件的版本范围声明（如 {@code [1.0.0]} 单点锁定或 {@code [1.0,2.0)} 区间），普通版本号原样返回。
     *
     * @param o 待解析版本的构件
     * @return 锁定具体版本号后的构件
     * @throws IOException 区间内无匹配版本或元数据拉取失败时抛出
     */
    private Artifact resolveVersionSpec(Artifact o) throws IOException {
        String v = o.version;
        if (v.length() < 2) {
            return o;
        }
        char loChar = v.charAt(0);
        char hiChar = v.charAt(v.length() - 1);
        if ((loChar != '[' && loChar != '(') || (hiChar != ']' && hiChar != ')')) {
            return o;
        }
        String inner = v.substring(1, v.length() - 1).trim();
        int comma = inner.indexOf(',');
        if (comma < 0) {
            return o.withVersion(inner);
        }
        String lo = inner.substring(0, comma).trim();
        String hi = inner.substring(comma + 1).trim();
        // 仅当区间边界显式声明 -SNAPSHOT 时才匹配快照
        boolean allowSnap = lo.endsWith("-SNAPSHOT") || hi.endsWith("-SNAPSHOT");
        String best = null;
        for (String cand : fetchVersions(o.group, o.name)) {
            if (!allowSnap && cand.endsWith("-SNAPSHOT")) {
                continue;
            }
            int cl = lo.isEmpty() ? 1 : Artifact.compareVersion(cand, lo);
            int ch = hi.isEmpty() ? -1 : Artifact.compareVersion(cand, hi);
            boolean inRange = (loChar == '[' ? cl >= 0 : cl > 0) && (hiChar == ']' ? ch <= 0 : ch < 0);
            if (inRange && (best == null || Artifact.compareVersion(cand, best) > 0)) {
                best = cand;
            }
        }
        if (best == null) {
            throw new IOException("No version matching " + v + " for " + o.group + ":" + o.name);
        }
        return o.withVersion(best);
    }

    /**
     * 从仓库根级 {@code maven-metadata.xml} 拉取并缓存指定构件的所有发布版本号列表。
     *
     * @param group 组织 ID
     * @param name  构件名
     * @return 元数据中声明的版本号列表
     * @throws IOException 所有仓库均未找到有效版本元数据时抛出
     */
    private List<String> fetchVersions(String group, String name) throws IOException {
        String key = group + ":" + name;
        List<String> cached = versionLists.get(key);
        if (cached != null) {
            return cached;
        }
        String rel = group.replace('.', '/') + '/' + name + "/maven-metadata.xml";
        IOException last = null;
        for (String repo : repos) {
            try {
                String xml = httpText(repo + "/" + rel, true);
                if (xml == null) {
                    continue;
                }
                NodeList nl = parseXml(xml.getBytes(StandardCharsets.UTF_8)).getElementsByTagName("version");
                List<String> list = new ArrayList<>(nl.getLength());
                for (int i = 0; i < nl.getLength(); i++) {
                    String s = nl.item(i).getTextContent().trim();
                    if (!s.isEmpty()) {
                        list.add(s);
                    }
                }
                versionLists.put(key, list);
                return list;
            } catch (IOException e) {
                last = e;
            }
        }
        throw new IOException("No version metadata: " + key, last);
    }

    // ---- 有效 POM（parent 链继承 / BOM import / relocation / exclusions） ----

    /**
     * 递归跟随 POM {@code <relocation>} 重定向链（上限 8 层防环），返回最终目标构件坐标。
     *
     * @param origin 原始构件坐标
     * @param reloc  三元重定向目标 {@code [group, name, version]}
     * @param depth  当前递归深度
     * @return 最终重定向目标构件
     * @throws IOException 发生循环重定向或目标 POM 缺失时抛出
     */
    private Artifact followRelocation(Artifact origin, String[] reloc, int depth) throws IOException {
        if (depth >= 8) {
            throw new IOException("Cyclic relocation: " + origin);
        }
        Artifact target = new Artifact(reloc[0] != null ? reloc[0] : origin.group, reloc[1] != null ? reloc[1] : origin.name, reloc[2] != null ? reloc[2] : origin.version, origin.classifier, origin.ext);
        Pom next = loadEffectivePom(target, new HashSet<>(), false);
        return next.relocation != null ? followRelocation(target, next.relocation, depth + 1) : target;
    }

    /**
     * 解析有效 POM。仅非 {@code pom} 叶子构件在自身描述符 404 时按无依赖放行；
     * parent、BOM、relocation 目标及显式 {@code @pom} 缺失均快速失败。
     *
     * @param ore              目标构件坐标
     * @param visiting         当前递归路径中正在解析的 GAV 集合（用于环检测）
     * @param allowLeafMissing 自身 POM 缺失时是否允许回退为 {@link #EMPTY_POM}
     * @return 解析合并后的有效 POM 模型
     * @throws IOException 检测到循环引用、POM 缺失或解析失败时抛出
     */
    private Pom loadEffectivePom(Artifact ore, Set<String> visiting, boolean allowLeafMissing) throws IOException {
        String coord = ore.gav();
        Pom cached = poms.get(coord);
        if (cached != null) {
            if (cached == EMPTY_POM && !allowLeafMissing) {
                throw new IOException("Missing POM: " + coord);
            }
            return cached;
        }
        if (!visiting.add(coord)) {
            throw new IOException("Cyclic POM: " + coord);
        }
        try {
            List<Element> chain = collectParentChain(ore, allowLeafMissing);
            if (chain == null) {
                poms.put(coord, EMPTY_POM);
                return EMPTY_POM;
            }
            Element self = chain.get(chain.size() - 1);
            Map<String, String> props = mergeProperties(chain, ore, self);
            Map<String, Dep> managed = mergeDependencyManagement(chain, props, visiting);
            List<Dep> deps = mergeDependencies(chain, props, managed);

            Element rel = child(child(self, "distributionManagement"), "relocation");
            String[] reloc = rel == null ? null : new String[]{exp(text(rel, "groupId"), props), exp(text(rel, "artifactId"), props), exp(text(rel, "version"), props)};
            String pkg = text(self, "packaging");
            Pom built = new Pom(pkg != null ? pkg : "jar", managed, deps, reloc);
            poms.put(coord, built);
            return built;
        } finally {
            visiting.remove(coord);
        }
    }

    /**
     * 沿 {@code <parent>} 向上追溯，返回自顶向下（最远祖先 -> 当前）的继承链；叶子允许缺失时返回 {@code null}。
     *
     * @param ore              起始构件坐标
     * @param allowLeafMissing 叶子自身 POM 缺失时是否返回 {@code null}
     * @return 自顶向下的 POM 根元素列表，或 {@code null}
     * @throws IOException 存在循环继承或必需 POM 缺失时抛出
     */
    private List<Element> collectParentChain(Artifact ore, boolean allowLeafMissing) throws IOException {
        List<Element> chain = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Artifact cur = ore;
        for (int depth = 0; depth < 16; depth++) {
            String key = cur.gav();
            if (!seen.add(key)) {
                throw new IOException("Cyclic parent POM: " + key);
            }
            Element root;
            try {
                root = loadRawPom(cur);
            } catch (FileNotFoundException e) {
                if (depth == 0 && allowLeafMissing) {
                    return null;
                }
                throw new IOException("Missing POM: " + key, e);
            } catch (IOException e) {
                if (depth == 0 && allowLeafMissing && new File(localDir, cur.path()).isFile()) {
                    return null;
                }
                throw e;
            }
            chain.add(root);
            Element parentEl = child(root, "parent");
            String pg = text(parentEl, "groupId");
            String pa = text(parentEl, "artifactId");
            String pv = text(parentEl, "version");
            if (pg == null || pa == null || pv == null) {
                break;
            }
            cur = new Artifact(pg, pa, pv, null, "pom");
        }
        Collections.reverse(chain);
        return chain;
    }

    /**
     * 沿 parent 继承链自顶向下合并 {@code <properties>} 并注入 {@code project.*} / {@code pom.*} / {@code project.parent.*} 内置变量。
     *
     * @param chain 自顶向下的 POM 文档根元素链
     * @param ore   当前构件坐标
     * @param self  当前构件自身 POM 根元素
     * @return 合并后的属性表
     */
    private static Map<String, String> mergeProperties(List<Element> chain, Artifact ore, Element self) {
        Map<String, String> props = new HashMap<>();
        for (Element pom : chain) {
            for (Element prop : children(child(pom, "properties"), null)) {
                props.put(prop.getTagName(), prop.getTextContent().trim());
            }
        }
        String[] values = {ore.group, ore.name, ore.version};
        String[] tags = {"groupId", "artifactId", "version"};
        Element selfParent = child(self, "parent");
        for (int i = 0; i < tags.length; i++) {
            props.put("project." + tags[i], values[i]);
            props.put("pom." + tags[i], values[i]);
            String pv = text(selfParent, tags[i]);
            if (pv != null) {
                props.put("project.parent." + tags[i], pv);
            }
        }
        return props;
    }

    /**
     * 按祖先到子 POM 顺序合并 {@code dependencyManagement}：同层显式声明优先于 BOM import，子层覆盖父层。
     *
     * @param chain    自顶向下的 POM 继承链
     * @param props    合并后的属性表
     * @param visiting BOM 环检测集合
     * @return 合并后的受管依赖映射（按冲突键索引）
     * @throws IOException 导入 BOM POM 缺失或循环依赖时抛出
     */
    private Map<String, Dep> mergeDependencyManagement(List<Element> chain, Map<String, String> props, Set<String> visiting) throws IOException {
        Map<String, Dep> managed = new LinkedHashMap<>();
        for (Element pom : chain) {
            Map<String, Dep> layer = new LinkedHashMap<>();
            List<Artifact> boms = new ArrayList<>();
            for (Element depEl : children(child(child(pom, "dependencyManagement"), "dependencies"), "dependency")) {
                Dep d = parseDep(depEl, props);
                if (d == null) {
                    continue;
                }
                if ("import".equals(d.scope) && "pom".equals(d.ext) && d.version != null) {
                    boms.add(new Artifact(d.group, d.name, d.version, null, "pom"));
                } else {
                    layer.put(Artifact.key(d.group, d.name, d.ext, d.classifier), d);
                }
            }
            for (Artifact bom : boms) {
                loadEffectivePom(bom, visiting, false).managed.forEach(layer::putIfAbsent);
            }
            managed.putAll(layer);
        }
        return managed;
    }

    /**
     * 沿继承链合并 {@code <dependencies>}，并应用 {@code dependencyManagement} 补齐缺失的版本、作用域与排除项。
     *
     * @param chain   自顶向下的 POM 继承链
     * @param props   合并后的属性表
     * @param managed 合并后的受管依赖映射
     * @return 最终有效依赖列表
     */
    private static List<Dep> mergeDependencies(List<Element> chain, Map<String, String> props, Map<String, Dep> managed) {
        Map<String, Dep> depMap = new LinkedHashMap<>();
        for (Element pom : chain) {
            for (Element depEl : children(child(pom, "dependencies"), "dependency")) {
                Dep d = parseDep(depEl, props);
                if (d == null) {
                    continue;
                }
                String key = Artifact.key(d.group, d.name, d.ext, d.classifier);
                Dep m = managed.get(key);
                if (m != null) {
                    String ver = d.version != null ? d.version : m.version;
                    String scope = !d.scope.isEmpty() ? d.scope : m.scope;
                    Set<String> ex = m.excludes.isEmpty() ? d.excludes : union(m.excludes, d.excludes);
                    d = new Dep(d.group, d.name, ver, scope, d.classifier, d.ext, d.optional || m.optional, ex);
                }
                depMap.put(key, d);
            }
        }
        return new ArrayList<>(depMap.values());
    }

    /**
     * 加载并解析单个构件的原始 POM XML 根元素 {@code <project>}（带内存字节缓存）。
     *
     * @param ore 目标构件坐标
     * @return {@code <project>} DOM 根元素
     * @throws IOException 下载或 XML 解析失败、或根节点非 {@code <project>} 时抛出
     */
    private Element loadRawPom(Artifact ore) throws IOException {
        String key = ore.gav();
        byte[] bytes = rawPoms.get(key);
        if (bytes == null) {
            bytes = Files.readAllBytes(fetch(ore.withExt("pom"), "pom").toPath());
            rawPoms.putIfAbsent(key, bytes);
        }
        Element root = parseXml(bytes).getDocumentElement();
        if (root == null || !"project".equals(root.getNodeName())) {
            throw new IOException("Invalid POM: " + key);
        }
        return root;
    }

    /**
     * 解析单个 {@code <dependency>} 元素并展开属性占位符与 {@code <exclusions>}。
     *
     * @param e     {@code <dependency>} XML 元素
     * @param props 属性表
     * @return 解析后的依赖项；缺少 {@code groupId} 或 {@code artifactId} 时返回 {@code null}
     */
    private static Dep parseDep(Element e, Map<String, String> props) {
        String group = exp(text(e, "groupId"), props);
        String name = exp(text(e, "artifactId"), props);
        if (group == null || name == null) {
            return null;
        }
        String type = exp(text(e, "type"), props);
        String classifier = exp(text(e, "classifier"), props);
        String ext = type == null || JAR_TYPES.contains(type) || "test-jar".equals(type) ? "jar" : type;
        if ("test-jar".equals(type) && classifier == null) {
            classifier = "tests";
        }
        Set<String> excludes = new HashSet<>();
        for (Element x : children(child(e, "exclusions"), "exclusion")) {
            String eg = exp(text(x, "groupId"), props);
            String ea = exp(text(x, "artifactId"), props);
            if (eg != null && ea != null) {
                excludes.add(eg + ":" + ea);
            }
        }
        String version = exp(text(e, "version"), props);
        String scope = Objects.toString(exp(text(e, "scope"), props), "");
        boolean optional = "true".equalsIgnoreCase(exp(text(e, "optional"), props));
        return new Dep(group, name, version, scope, classifier, ext, optional, excludes);
    }

    // ---- HTTP ----

    /**
     * 打开连接：手动跟随最多 5 次重定向（支持 {@code http <-> https} 与 307/308），
     * 并拦截 {@code text/html} 响应以防网关认证页或错误页污染缓存。
     *
     * @param url          请求 URL
     * @param allowMissing 是否在 403/404/410 时返回 {@code null}
     * @return 已建立且状态码有效的连接，或 {@code null}
     * @throws IOException 重定向超限、返回 HTML 或非 2xx 响应时抛出
     */
    private URLConnection open(String url, boolean allowMissing) throws IOException {
        String cur = url;
        for (int hops = 0; hops < 6; hops++) {
            URL u = URI.create(cur).toURL();
            URLConnection conn = u.openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            if (!(conn instanceof HttpURLConnection)) {
                return conn;
            }
            HttpURLConnection http = (HttpURLConnection) conn;
            http.setInstanceFollowRedirects(false);
            http.setRequestProperty("User-Agent", "MavenRepository/1.0");
            int code = http.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = http.getHeaderField("Location");
                http.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IOException("Empty Location: " + cur);
                }
                try {
                    cur = u.toURI().resolve(location).toString();
                } catch (URISyntaxException | IllegalArgumentException e) {
                    throw new IOException("Invalid Location: " + location, e);
                }
                continue;
            }
            String contentType = http.getContentType();
            if (code >= 200 && code < 300 && (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("text/html"))) {
                return http;
            }
            http.disconnect();
            if (allowMissing && (code == 404 || code == 403 || code == 410)) {
                return null;
            }
            if (code == 404) {
                throw new FileNotFoundException(cur);
            }
            throw new IOException((code >= 200 && code < 300 ? "HTML response: " : "HTTP " + code + ": ") + cur);
        }
        throw new IOException("Too many redirects: " + url);
    }

    /**
     * 创建有界守护线程池（4~8 线程，空闲 30 秒回收），不阻塞 JVM 退出。
     *
     * @return 配置好的守护线程池
     */
    private static ThreadPoolExecutor createPool() {
        int max = Math.min(8, Math.max(4, Runtime.getRuntime().availableProcessors()));
        ThreadPoolExecutor exec = new ThreadPoolExecutor(max, max, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "taboolib-maven-fetch");
            t.setDaemon(true);
            return t;
        });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    /**
     * 解析 XML 字节数组并禁用 DOCTYPE 与实体展开以防御 XXE。
     *
     * @param data XML 原始字节
     * @return 解析得到的 DOM 文档
     * @throws IOException XML 语法非法或包含被禁用的 DOCTYPE 时抛出
     */
    private static Document parseXml(byte[] data) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(data));
        } catch (Exception e) {
            throw new IOException("Invalid XML", e);
        }
    }

    /**
     * 迭代展开 {@code ${key}} 属性占位符（最多 8 轮，防循环引用）。
     *
     * @param raw   原始字符串（可为 {@code null}）
     * @param props 属性表
     * @return 展开后的字符串
     */
    private static String exp(String raw, Map<String, String> props) {
        String cur = raw;
        for (int i = 0; i < 8 && cur != null && cur.contains("${"); i++) {
            Matcher m = PROP.matcher(cur);
            StringBuffer sb = new StringBuffer();
            boolean changed = false;
            while (m.find()) {
                String value = props.get(m.group(1));
                if (value != null) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(value));
                    changed = true;
                }
            }
            cur = m.appendTail(sb).toString();
            if (!changed) {
                break;
            }
        }
        return cur;
    }

    /**
     * 返回两个排除规则集合的并集新副本。
     *
     * @param a 集合 A
     * @param b 集合 B
     * @return 合并后的新集合
     */
    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> merged = new HashSet<>(a);
        merged.addAll(b);
        return merged;
    }

    /**
     * 排除集 {@code a} 是否至少与 {@code b} 一样宽松（{@code a} 的每条规则都被 {@code b} 覆盖）。
     *
     * @param a 待比较的排除集 A
     * @param b 待比较的排除集 B
     * @return {@code a} 覆盖范围不严格大于 {@code b} 时返回 {@code true}
     */
    private static boolean isAtLeastAsPermissive(Set<String> a, Set<String> b) {
        for (String rule : a) {
            int sep = rule.indexOf(':');
            if (sep <= 0 ? !b.contains(rule) && !b.contains("*:*") : !excluded(rule.substring(0, sep), rule.substring(sep + 1), b)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 规则集是否覆盖 {@code g:a}（精确、{@code g:*}、{@code *:a}、{@code *:*}）；同时用于构件排除与排除集之间的覆盖判定。
     *
     * @param g  组织 ID
     * @param a  构件名
     * @param ex 排除规则集
     * @return 命中排除时返回 {@code true}
     */
    private static boolean excluded(String g, String a, Set<String> ex) {
        return ex.contains(g + ":" + a) || ex.contains(g + ":*") || ex.contains("*:" + a) || ex.contains("*:*");
    }

    /**
     * 获取父元素下首个匹配标签名的直接子元素。
     *
     * @param parent 父元素（可为 {@code null}）
     * @param tag    子元素标签名
     * @return 首个匹配子元素，不存在时返回 {@code null}
     */
    private static Element child(Element parent, String tag) {
        List<Element> list = children(parent, tag);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 获取父元素下所有匹配标签名（{@code tag == null} 时匹配全部元素）的直接子元素列表。
     *
     * @param parent 父元素（可为 {@code null}）
     * @param tag    目标标签名（为 {@code null} 时返回所有直接子元素）
     * @return 子元素列表
     */
    private static List<Element> children(Element parent, String tag) {
        if (parent == null) {
            return Collections.emptyList();
        }
        List<Element> list = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && (tag == null || tag.equals(n.getNodeName()))) {
                list.add((Element) n);
            }
        }
        return list;
    }

    /**
     * 读取父元素下首个指定标签子元素的去空白文本，缺失或空白时返回 {@code null}。
     *
     * @param parent 父元素（可为 {@code null}）
     * @param tag    子元素标签名
     * @return 非空文本或 {@code null}
     */
    private static String text(Element parent, String tag) {
        Element e = child(parent, tag);
        String t = e != null ? e.getTextContent().trim() : "";
        return t.isEmpty() ? null : t;
    }

    /**
     * 不可变的 Maven 构件坐标 {@code group:name:version[:classifier][@ext]}（{@code ext} 默认 {@code jar}），
     * 附带零依赖的版本比较、SHA-1 摘要与原子落盘工具。
     */
    public static final class Artifact {

        /** 版本分词：在 {@code . - _} 处切分，并在数字与非分隔字符交界处零宽切分。 */
        private static final Pattern VERSION_SPLIT = Pattern.compile("[._-]|(?<=\\d)(?=[^\\d._-])|(?<=[^\\d._-])(?=\\d)");

        /** 组织 ID（{@code groupId}）。 */
        public final String group;

        /** 构件名（{@code artifactId}）。 */
        public final String name;

        /** 版本号或版本范围表达式（如 {@code 1.2.3}、{@code [1.0,2.0)}）。 */
        public final String version;

        /** 可选分类器，未指定时为 {@code null}。 */
        public final String classifier;

        /** 产物文件扩展名（默认 {@code jar}）。 */
        public final String ext;

        /**
         * 构造完整 Maven 构件坐标。
         *
         * @param group      组织 ID（非空）
         * @param name       构件名（非空）
         * @param version    版本号或版本范围（非空）
         * @param classifier 可选分类器（空串归一化为 {@code null}）
         * @param ext        扩展名（为空时默认 {@code jar}）
         */
        public Artifact(String group, String name, String version, String classifier, String ext) {
            this.group = require(group, "group");
            this.name = require(name, "name");
            this.version = require(version, "version");
            this.classifier = classifier != null && !classifier.isEmpty() ? classifier : null;
            this.ext = ext != null && !ext.isEmpty() ? ext : "jar";
        }

        /**
         * 构造默认扩展名为 {@code jar}、无分类器的构件坐标。
         *
         * @param group   组织 ID
         * @param name    构件名
         * @param version 版本号或版本范围
         */
        public Artifact(String group, String name, String version) {
            this(group, name, version, null, "jar");
        }

        /**
         * 解析标准坐标 {@code group:name:version[:classifier][@ext]}。
         *
         * @param notation 坐标字符串
         * @return 解析得到的构件实例
         */
        public static Artifact parse(String notation) {
            String s = require(notation, "notation");
            String ext = "jar";
            int at = s.indexOf('@');
            if (at > 0) {
                ext = s.substring(at + 1).trim();
                s = s.substring(0, at);
            }
            String[] parts = s.split(":", -1);
            if (parts.length < 3 || parts.length > 4) {
                throw new IllegalArgumentException("Invalid artifact: " + notation);
            }
            return new Artifact(parts[0], parts[1], parts[2], parts.length == 4 ? parts[3] : null, ext);
        }

        /**
         * 兼容标准 {@code g:a:v[:cls][@ext]} 与旧版 Aether {@code g:a:ext[:cls]:v} 坐标（忽略前导 {@code !}）。
         *
         * @param raw 坐标字符串
         * @return 解析得到的构件实例
         */
        public static Artifact parseCompat(String raw) {
            String s = require(raw, "notation");
            if (s.startsWith("!")) {
                s = s.substring(1).trim();
            }
            if (s.indexOf('@') > 0) {
                return parse(s);
            }
            String[] parts = s.split(":", -1);
            if (parts.length == 5) {
                return new Artifact(parts[0], parts[1], parts[4], parts[3], parts[2]);
            }
            if (parts.length == 4 && (isKnownExtension(parts[2]) || (!parts[3].isEmpty() && Character.isDigit(parts[3].charAt(0))))) {
                return new Artifact(parts[0], parts[1], parts[3], null, parts[2]);
            }
            return parse(s);
        }

        /**
         * 判断字符串是否为常见 Maven 产物扩展名（用于区分旧版 Aether 4 段坐标）。
         *
         * @param s 待检分段
         * @return 为已知扩展名时返回 {@code true}
         */
        private static boolean isKnownExtension(String s) {
            return "jar".equals(s) || "zip".equals(s) || "pom".equals(s) || "war".equals(s) || "ear".equals(s) || "aar".equals(s) || "tar.gz".equals(s);
        }

        /**
         * 返回依赖冲突仲裁键（不含版本）：{@code group:name:ext[:classifier]}，
         * 避免主包与平台原生包（如 {@code linux-x86_64}）互相覆盖。
         *
         * @return 冲突仲裁键
         */
        public String key() {
            return key(group, name, ext, classifier);
        }

        /**
         * 按给定字段拼接冲突仲裁键 {@code group:name:ext[:classifier]}。
         *
         * @param group      组织 ID
         * @param name       构件名
         * @param ext        扩展名（为空时默认 {@code jar}）
         * @param classifier 可选分类器
         * @return 冲突仲裁键
         */
        static String key(String group, String name, String ext, String classifier) {
            String k = group + ':' + name + ':' + (ext != null && !ext.isEmpty() ? ext : "jar");
            return classifier != null && !classifier.isEmpty() ? k + ':' + classifier : k;
        }

        /**
         * 返回 POM 缓存键 {@code group:name:version}。
         *
         * @return GAV 缓存键
         */
        String gav() {
            return group + ':' + name + ':' + version;
        }

        /**
         * 判断当前版本是否为 {@code -SNAPSHOT} 快照版本。
         *
         * @return 为快照版本时返回 {@code true}
         */
        public boolean isSnapshot() {
            return version.endsWith("-SNAPSHOT");
        }

        /**
         * 返回替换为新版本号的不可变副本。
         *
         * @param v 新版本号
         * @return 新构件坐标实例
         */
        public Artifact withVersion(String v) {
            return new Artifact(group, name, v, classifier, ext);
        }

        /**
         * 返回替换扩展名后的不可变副本；目标为 {@code pom} 时剥离分类器（所有分类器构件共享同一 POM）。
         *
         * @param e 新扩展名
         * @return 新构件坐标实例
         */
        public Artifact withExt(String e) {
            return new Artifact(group, name, version, "pom".equals(e) ? null : classifier, e);
        }

        /**
         * 返回 Maven 2 布局下的版本目录，如 {@code org/example/demo/1.0.0}。
         *
         * @return 相对版本目录路径
         */
        public String versionDir() {
            return group.replace('.', '/') + '/' + name + '/' + version;
        }

        /**
         * 返回默认版本号与扩展名对应的 Maven 2 相对文件路径。
         *
         * @return 相对文件路径
         */
        public String path() {
            return path(version, ext);
        }

        /**
         * 以实际版本号（如 SNAPSHOT 时间戳版本）与扩展名拼接文件路径；{@code pom} 不拼接分类器。
         *
         * @param resolvedVersion 实际文件名中的版本号
         * @param overrideExt     覆盖扩展名
         * @return Maven 2 相对文件路径
         */
        public String path(String resolvedVersion, String overrideExt) {
            String cls = classifier != null && !"pom".equals(overrideExt) ? "-" + classifier : "";
            return versionDir() + '/' + name + '-' + resolvedVersion + cls + '.' + overrideExt;
        }

        /**
         * 按 Maven {@code ComparableVersion} 语义比较版本号：在 {@code . - _} 及数字/字母交界处分词，
         * 数字段按数值比较且尾随零等价（{@code 1.0 == 1.0.0}），数字段优先于限定词；限定词权重为
         * {@code alpha < beta < milestone < rc/cr < snapshot < ""/ga/final/release < sp < 未知}，
         * {@code a/b/m} 仅在紧随数字时视作预发布简写。
         *
         * @param a 左侧版本号
         * @param b 右侧版本号
         * @return 负数表示 {@code a < b}，{@code 0} 表示等价，正数表示 {@code a > b}
         */
        public static int compareVersion(String a, String b) {
            if (Objects.equals(a, b)) {
                return 0;
            }
            List<String> ta = tokenize(a);
            List<String> tb = tokenize(b);
            int len = Math.max(ta.size(), tb.size());
            for (int i = 0; i < len; i++) {
                String pa = i < ta.size() ? ta.get(i) : "";
                String pb = i < tb.size() ? tb.get(i) : "";
                if (pa.equalsIgnoreCase(pb)) {
                    continue;
                }
                boolean na = isDigits(pa);
                boolean nb = isDigits(pb);
                if (na && nb) {
                    String ra = stripZeros(pa);
                    String rb = stripZeros(pb);
                    int cmp = ra.length() != rb.length() ? Integer.compare(ra.length(), rb.length()) : ra.compareTo(rb);
                    if (cmp != 0) {
                        return cmp;
                    }
                } else if (na && pb.isEmpty() || nb && pa.isEmpty()) {
                    // 缺失段视为 0，仅当多余数字段非零时更大
                    if (!"0".equals(stripZeros(na ? pa : pb))) {
                        return na ? 1 : -1;
                    }
                } else if (na || nb) {
                    return na ? 1 : -1;
                } else {
                    int ra = qualifierRank(pa, i + 1 < ta.size() && isDigits(ta.get(i + 1)));
                    int rb = qualifierRank(pb, i + 1 < tb.size() && isDigits(tb.get(i + 1)));
                    int cmp = ra != rb ? Integer.compare(ra, rb) : ra == 8 ? pa.compareToIgnoreCase(pb) : 0;
                    if (cmp != 0) {
                        return cmp;
                    }
                }
            }
            return 0;
        }

        /**
         * 计算本地文件的 SHA-1 摘要（40 位小写十六进制）。
         *
         * @param file 目标文件
         * @return 40 位小写十六进制 SHA-1 字符串
         * @throws IOException 读取文件失败时抛出
         */
        public static String sha1(File file) throws IOException {
            MessageDigest md = sha1Digest();
            try (InputStream in = Files.newInputStream(file.toPath())) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) != -1; ) {
                    md.update(buf, 0, n);
                }
            }
            return hex(md.digest());
        }

        /**
         * 计算字节数组的 SHA-1 摘要（40 位小写十六进制）。
         *
         * @param data 原始字节数组
         * @return 40 位小写十六进制 SHA-1 字符串
         */
        public static String sha1(byte[] data) {
            return hex(sha1Digest().digest(data));
        }

        /**
         * 移动替换至目标路径，优先原子移动，文件系统不支持时降级为普通覆盖。
         *
         * @param src 源临时文件
         * @param dst 目标文件
         * @throws IOException 创建父目录或移动失败时抛出
         */
        public static void atomicMove(File src, File dst) throws IOException {
            mkdirs(dst.getParentFile());
            try {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException ignored) {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        }

        /**
         * 确保目录存在（兼容并发创建竞争）。
         *
         * @param dir 目标目录
         * @throws IOException 目录创建失败时抛出
         */
        static void mkdirs(File dir) throws IOException {
            if (dir != null && !dir.exists() && !dir.mkdirs() && !dir.exists()) {
                throw new IOException("Cannot create dir: " + dir);
            }
        }

        /**
         * 以 8 KB 缓冲将输入流完整拷贝到输出流。
         *
         * @param in  来源输入流
         * @param out 目标输出流
         * @throws IOException 读写失败时抛出
         */
        static void copy(InputStream in, OutputStream out) throws IOException {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) != -1; ) {
                out.write(buf, 0, n);
            }
        }

        /**
         * 按 {@link #VERSION_SPLIT} 将版本号切分为非空词元列表。
         *
         * @param v 版本号字符串
         * @return 词元列表
         */
        private static List<String> tokenize(String v) {
            List<String> out = new ArrayList<>();
            for (String t : VERSION_SPLIT.split(v)) {
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
            return out;
        }

        /**
         * 判断非空字符串是否全部由 ASCII 数字构成。
         *
         * @param s 待检词元
         * @return 全为数字且非空时返回 {@code true}
         */
        private static boolean isDigits(String s) {
            for (int i = 0; i < s.length(); i++) {
                if (s.charAt(i) < '0' || s.charAt(i) > '9') {
                    return false;
                }
            }
            return !s.isEmpty();
        }

        /**
         * 去除数字串的前导零（全零时保留单个 {@code "0"}）。
         *
         * @param digits 纯数字字符串
         * @return 规范化数字串
         */
        private static String stripZeros(String digits) {
            int i = 0;
            while (i < digits.length() - 1 && digits.charAt(i) == '0') {
                i++;
            }
            return digits.substring(i);
        }

        /**
         * 计算 Maven 标准限定词权重；未知限定词为 {@code 8} 并按字典序比较。
         *
         * @param q           限定词文本
         * @param nextIsDigit 后继词元是否为数字（用于识别 {@code a/b/m} 简写）
         * @return 权重值（越大越新）
         */
        private static int qualifierRank(String q, boolean nextIsDigit) {
            switch (q.toLowerCase(Locale.ROOT)) {
                case "alpha":
                    return 1;
                case "beta":
                    return 2;
                case "milestone":
                    return 3;
                case "rc":
                case "cr":
                    return 4;
                case "snapshot":
                    return 5;
                case "":
                case "ga":
                case "final":
                case "release":
                    return 6;
                case "sp":
                    return 7;
                case "a":
                    return nextIsDigit ? 1 : 8;
                case "b":
                    return nextIsDigit ? 2 : 8;
                case "m":
                    return nextIsDigit ? 3 : 8;
                default:
                    return 8;
            }
        }

        /**
         * 创建 {@code SHA-1} 摘要实例。
         *
         * @return {@link MessageDigest} 实例
         */
        private static MessageDigest sha1Digest() {
            try {
                return MessageDigest.getInstance("SHA-1");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        /**
         * 将字节数组格式化为定长小写十六进制字符串。
         *
         * @param bytes 原始字节数组
         * @return 小写十六进制字符串
         */
        private static String hex(byte[] bytes) {
            return String.format("%0" + bytes.length * 2 + "x", new BigInteger(1, bytes));
        }

        /**
         * 校验并裁剪必填字符串参数。
         *
         * @param value 参数值
         * @param field 参数名（用于异常提示）
         * @return 去除首尾空白后的非空字符串
         */
        private static String require(String value, String field) {
            if (value == null || value.trim().isEmpty()) {
                throw new IllegalArgumentException(field + " must not be blank");
            }
            return value.trim();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Artifact)) {
                return false;
            }
            Artifact other = (Artifact) o;
            return group.equals(other.group) && name.equals(other.name) && version.equals(other.version) && Objects.equals(classifier, other.classifier) && ext.equals(other.ext);
        }

        @Override
        public int hashCode() {
            return Objects.hash(group, name, version, classifier, ext);
        }

        /**
         * 标准坐标文本（省略默认 {@code @jar} 与空分类器）。
         */
        @Override
        public String toString() {
            String s = group + ':' + name + ':' + version + (classifier != null ? ":" + classifier : "");
            return "jar".equals(ext) ? s : s + '@' + ext;
        }
    }

    /**
     * 已解析的有效 POM 缓存模型（含合并后的受管依赖、有效依赖与重定向信息）。
     */
    private static final class Pom {
        /** POM 打包类型（如 {@code jar}、{@code pom}）。 */
        final String packaging;
        /** 合并后的 {@code dependencyManagement} 映射（按冲突键索引）。 */
        final Map<String, Dep> managed;
        /** 合并后的有效依赖列表。 */
        final List<Dep> deps;
        /** 重定向三元组 {@code [group, name, version]}，未重定向时为 {@code null}。 */
        final String[] relocation;

        /**
         * 构造有效 POM 模型。
         *
         * @param packaging  打包类型
         * @param managed    受管依赖表
         * @param deps       有效依赖列表
         * @param relocation 重定向三元组（可为 {@code null}）
         */
        Pom(String packaging, Map<String, Dep> managed, List<Dep> deps, String[] relocation) {
            this.packaging = packaging;
            this.managed = managed;
            this.deps = deps;
            this.relocation = relocation;
        }
    }

    /**
     * 单条 POM {@code <dependency>} 解析记录。
     */
    private static final class Dep {
        /** 依赖组织 ID。 */
        final String group;
        /** 依赖构件名。 */
        final String name;
        /** 依赖版本（在合并 {@code dependencyManagement} 前可为 {@code null}）。 */
        final String version;
        /** 依赖作用域（如 {@code compile}、{@code runtime}、{@code import}）。 */
        final String scope;
        /** 可选分类器。 */
        final String classifier;
        /** 产物扩展名。 */
        final String ext;
        /** 是否为可选依赖。 */
        final boolean optional;
        /** 传递排除规则集合（{@code group:artifact} 格式）。 */
        final Set<String> excludes;

        /**
         * 构造依赖项记录。
         *
         * @param group      组织 ID
         * @param name       构件名
         * @param version    版本号
         * @param scope      作用域
         * @param classifier 分类器
         * @param ext        扩展名
         * @param optional   是否可选
         * @param excludes   排除规则集
         */
        Dep(String group, String name, String version, String scope, String classifier, String ext, boolean optional, Set<String> excludes) {
            this.group = group;
            this.name = name;
            this.version = version;
            this.scope = scope;
            this.classifier = classifier;
            this.ext = ext;
            this.optional = optional;
            this.excludes = excludes;
        }
    }
}

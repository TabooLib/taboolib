package taboolib.boot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import taboolib.boot.MavenRepository.Artifact;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class MavenRepositoryFetchTest {

    @TempDir
    Path tempDir;

    @Test
    void constructorValidatesRepositories() {
        File dir = tempDir.resolve("repo").toFile();
        assertThrows(NullPointerException.class, () -> new MavenRepository(null, Collections.singletonList("http://a")));
        assertThrows(NullPointerException.class, () -> new MavenRepository(dir, null));
        assertThrows(IllegalArgumentException.class, () -> new MavenRepository(dir, Collections.emptyList()));
        assertThrows(IllegalArgumentException.class, () -> new MavenRepository(dir, Arrays.asList("  ", "///")));
    }

    @Test
    void concurrentCrossClassLoaderFetchAndWarmCache() throws Exception {
        try (BootTestKit.RepoServer repo = new BootTestKit.RepoServer()) {
            byte[] jarBytes = BootTestKit.buildJar(tempDir, "demo.Hello", "package demo; public class Hello {}", null);
            repo.putWithSha1("/org/example/hello/1.0.0/hello-1.0.0.jar", jarBytes);

            File local = tempDir.resolve("repo-concurrent").toFile();
            URL classes = MavenRepository.class.getProtectionDomain().getCodeSource().getLocation();

            try (URLClassLoader clA = new BootTestKit.ChildFirstLoader(new URL[]{classes}, ClassLoader.getSystemClassLoader());
                 URLClassLoader clB = new BootTestKit.ChildFirstLoader(new URL[]{classes}, ClassLoader.getSystemClassLoader())) {
                Class<?> lodeA = clA.loadClass(MavenRepository.class.getName());
                Class<?> lodeB = clB.loadClass(MavenRepository.class.getName());
                Class<?> oreA = clA.loadClass(Artifact.class.getName());
                Class<?> oreB = clB.loadClass(Artifact.class.getName());
                assertNotSame(lodeA, lodeB);

                Object instA = lodeA.getConstructor(File.class, List.class).newInstance(local, Collections.singletonList(repo.url() + "///"));
                Object instB = lodeB.getConstructor(File.class, List.class).newInstance(local, Collections.singletonList(repo.url()));
                Object targetA = oreA.getMethod("parse", String.class).invoke(null, "org.example:hello:1.0.0");
                Object targetB = oreB.getMethod("parse", String.class).invoke(null, "org.example:hello:1.0.0");

                int threads = 8;
                ExecutorService pool = Executors.newFixedThreadPool(threads);
                CountDownLatch ready = new CountDownLatch(threads);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<File>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    boolean useA = (i % 2 == 0);
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        return (File) (useA ? lodeA : lodeB).getMethod("fetch", useA ? oreA : oreB)
                                .invoke(useA ? instA : instB, useA ? targetA : targetB);
                    }));
                }
                ready.await();
                go.countDown();
                File first = futures.get(0).get();
                for (Future<File> f : futures) {
                    assertEquals(first, f.get());
                }
                pool.shutdownNow();
                assertEquals(1, repo.hits("/org/example/hello/1.0.0/hello-1.0.0.jar"));
            }

            // 温启动新实例命中本地已校验缓存：0 请求
            int before = repo.totalHits();
            MavenRepository warm = new MavenRepository(local, Collections.singletonList(repo.url()));
            File cached = warm.fetch(Artifact.parse("org.example:hello:1.0.0"));
            assertTrue(cached.isFile());
            assertEquals(before, repo.totalHits());
            // 同实例二次命中内存 verified 快路径
            assertEquals(cached, warm.fetch(Artifact.parse("org.example:hello:1.0.0")));
            assertEquals(before, repo.totalHits());
        }
    }

    @Test
    void redirectsSha1EdgeCasesHtmlRejectionAndMultiRepoFallback() throws Exception {
        try (BootTestKit.RepoServer primary = new BootTestKit.RepoServer();
             BootTestKit.RepoServer mirror = new BootTestKit.RepoServer()) {
            byte[] jarBytes = BootTestKit.buildJar(tempDir, "demo.Ok", "package demo; public class Ok {}", null);

            // 跨端口绝对 URL 301 重定向 + 相对路径 307 重定向
            mirror.putWithSha1("/org/example/target/1.0/target-1.0.jar", jarBytes);
            primary.redirect("/org/example/moved/1.0/moved-1.0.jar", mirror.url() + "/org/example/target/1.0/target-1.0.jar", 301);
            primary.redirect("/org/example/moved/1.0/moved-1.0.jar.sha1", mirror.url() + "/org/example/target/1.0/target-1.0.jar.sha1", 307);

            // 缺少 Location 头的重定向、非法 URI 重定向、重定向死循环
            primary.redirect("/org/example/noloc/1.0/noloc-1.0.jar", "", 302);
            primary.redirect("/org/example/badloc/1.0/badloc-1.0.jar", "http://bad host/path", 302);
            primary.redirect("/org/example/loop/1.0/loop-1.0.jar", "/org/example/loop/1.0/loop-1.0.jar", 302);

            // 可选 .sha1 边界：403 / 410 / 空文件放行；500 / 非法 hex / 不匹配均拒绝
            primary.put("/org/example/s3/1.0/s3-1.0.jar", jarBytes);
            primary.status("/org/example/s3/1.0/s3-1.0.jar.sha1", 403);
            primary.put("/org/example/gone/1.0/gone-1.0.jar", jarBytes);
            primary.status("/org/example/gone/1.0/gone-1.0.jar.sha1", 410);
            primary.put("/org/example/emptysha/1.0/emptysha-1.0.jar", jarBytes);
            primary.putText("/org/example/emptysha/1.0/emptysha-1.0.jar.sha1", "   ");

            primary.put("/org/example/corrupt/1.0/corrupt-1.0.jar", jarBytes);
            primary.putText("/org/example/corrupt/1.0/corrupt-1.0.jar.sha1", "0000000000000000000000000000000000000000");
            primary.put("/org/example/badsha/1.0/badsha-1.0.jar", jarBytes);
            primary.putText("/org/example/badsha/1.0/badsha-1.0.jar.sha1", "not-a-valid-sha1");
            primary.put("/org/example/sha500/1.0/sha500-1.0.jar", jarBytes);
            primary.status("/org/example/sha500/1.0/sha500-1.0.jar.sha1", 500);
            primary.putHtml("/org/example/hijack/1.0/hijack-1.0.jar", "<html><body>Portal</body></html>");

            // 多仓库回退：主仓 500，备仓成功
            primary.status("/org/example/fallback/1.0/fallback-1.0.jar", 500);
            mirror.putWithSha1("/org/example/fallback/1.0/fallback-1.0.jar", jarBytes);

            MavenRepository stone = new MavenRepository(tempDir.resolve("repo-net").toFile(), Arrays.asList(primary.url(), mirror.url()));
            assertTrue(stone.fetch(Artifact.parse("org.example:moved:1.0")).isFile());
            assertTrue(stone.fetch(Artifact.parse("org.example:s3:1.0")).isFile());
            assertTrue(stone.fetch(Artifact.parse("org.example:gone:1.0")).isFile());
            assertTrue(stone.fetch(Artifact.parse("org.example:emptysha:1.0")).isFile());
            assertTrue(stone.fetch(Artifact.parse("org.example:fallback:1.0")).isFile());

            assertThrows(IOException.class, () -> stone.fetch(Artifact.parse("org.example:noloc:1.0")));
            assertThrows(IOException.class, () -> stone.fetch(Artifact.parse("org.example:badloc:1.0")));
            assertThrows(IOException.class, () -> stone.fetch(Artifact.parse("org.example:loop:1.0")));
            assertThrows(IOException.class, () -> stone.fetch(Artifact.parse("org.example:corrupt:1.0")));
            assertThrows(IOException.class, () -> stone.fetch(Artifact.parse("org.example:badsha:1.0")));
            assertThrows(IOException.class, () -> stone.fetch(Artifact.parse("org.example:sha500:1.0")));
            assertThrows(IOException.class, () -> stone.fetch(Artifact.parse("org.example:hijack:1.0")));
        }
    }

    @Test
    void fileProtocolRepositorySupportsFetchAndMissingLeafPom() throws Exception {
        Path remoteDir = tempDir.resolve("file-remote");
        byte[] jarBytes = BootTestKit.buildJar(tempDir, "demo.Local", "package demo; public class Local {}", null);
        Path jarPath = remoteDir.resolve("org/example/localonly/1.0/localonly-1.0.jar");
        Files.createDirectories(jarPath.getParent());
        Files.write(jarPath, jarBytes);

        MavenRepository stone = new MavenRepository(tempDir.resolve("file-local").toFile(), Collections.singletonList(remoteDir.toUri().toString()));
        // 裸 JAR 无 .pom 在 file:// 仓库下应顺利解析
        assertEquals(1, stone.resolve(Collections.singletonList(Artifact.parse("org.example:localonly:1.0"))).size());
        assertThrows(IOException.class, () -> stone.fetch(Artifact.parse("org.example:absent:1.0")));
    }

    @Test
    void snapshotMetadataVariantsDirectSnapshotAndExactOfflineFallback() throws Exception {
        File local = tempDir.resolve("repo-snap").toFile();
        byte[] jarBytes = BootTestKit.buildJar(tempDir, "demo.Snap", "package demo; public class Snap {}", null);
        Artifact mainSnap = Artifact.parse("org.example:snap:1.0.0-SNAPSHOT");
        Artifact shadedSnap = Artifact.parse("org.example:snap:1.0.0-SNAPSHOT:shaded");
        Artifact directSnap = Artifact.parse("org.example:direct:1.0.0-SNAPSHOT");

        String tsVer = "1.0.0-20261128.030000-2";
        String shadedVer = "1.0.0-20261128.030500-3";
        File downloadedMain;
        File downloadedShaded;
        String closedUrl;

        try (BootTestKit.RepoServer repo = new BootTestKit.RepoServer()) {
            closedUrl = repo.url();
            // snapshotVersion 精确匹配 classifier + 回退 snapshot(timestamp/buildNumber)
            String metadata = "<metadata><versioning>"
                    + "<snapshot><timestamp>20261128.030000</timestamp><buildNumber>2</buildNumber></snapshot>"
                    + "<snapshotVersions>"
                    + "<snapshotVersion><classifier>shaded</classifier><extension>jar</extension><value>" + shadedVer + "</value></snapshotVersion>"
                    + "</snapshotVersions></versioning></metadata>";
            repo.putText("/org/example/snap/1.0.0-SNAPSHOT/maven-metadata.xml", metadata);
            repo.putWithSha1("/org/example/snap/1.0.0-SNAPSHOT/snap-" + tsVer + ".jar", jarBytes);
            repo.putWithSha1("/org/example/snap/1.0.0-SNAPSHOT/snap-" + shadedVer + "-shaded.jar", jarBytes);
            // 无 maven-metadata.xml 时直拉 -SNAPSHOT.jar
            repo.putWithSha1("/org/example/direct/1.0.0-SNAPSHOT/direct-1.0.0-SNAPSHOT.jar", jarBytes);

            MavenRepository online = new MavenRepository(local, Collections.singletonList(repo.url()));
            downloadedMain = online.fetch(mainSnap);
            downloadedShaded = online.fetch(shadedSnap);
            assertEquals("snap-" + tsVer + ".jar", downloadedMain.getName());
            assertEquals("snap-" + shadedVer + "-shaded.jar", downloadedShaded.getName());
            assertEquals("direct-1.0.0-SNAPSHOT.jar", online.fetch(directSnap).getName());
        }

        // 在同一缓存目录放入时间戳更新的 -sources.jar/-javadoc.jar 以及更早/更新的两个主包，验证精确选出最新主包
        File olderMain = new File(downloadedMain.getParentFile(), "snap-1.0.0-20261128.010000-1.jar");
        File newerMain = new File(downloadedMain.getParentFile(), "snap-1.0.0-20261128.050000-5.jar");
        File sourcesJar = new File(downloadedMain.getParentFile(), "snap-1.0.0-20261128.090000-9-sources.jar");
        File javadocJar = new File(downloadedMain.getParentFile(), "snap-1.0.0-20261128.090000-9-javadoc.jar");
        for (File f : Arrays.asList(olderMain, newerMain, sourcesJar, javadocJar)) {
            Files.write(f.toPath(), jarBytes);
            Files.write(new File(f.getPath() + ".sha1").toPath(), Artifact.sha1(jarBytes).getBytes(StandardCharsets.UTF_8));
        }

        MavenRepository offline = new MavenRepository(local, Collections.singletonList(closedUrl), 1000);
        assertEquals(newerMain, offline.fetch(mainSnap));
        assertEquals(downloadedShaded, offline.fetch(shadedSnap));
        assertEquals(sourcesJar, offline.fetch(Artifact.parse("org.example:snap:1.0.0-SNAPSHOT:sources")));
        // 完全不存在本地缓存的 SNAPSHOT 在断网时必须报错
        assertThrows(IOException.class, () -> offline.fetch(Artifact.parse("org.example:never-cached:1.0.0-SNAPSHOT")));
    }

    @Test
    void reusesLockedPreExistingJarWithMatchingSha1WithoutOverwriting() throws Exception {
        byte[] jarBytes = BootTestKit.buildJar(tempDir, "demo.Locked", "package demo; public class Locked {}", null);
        File localRoot = tempDir.resolve("repo-locked").toFile();

        // 模拟 Paper 26.2 在 libraries/ 下预置并持锁打开同名 JAR（无伴生 .sha1）
        File preExistingWithSha = new File(localRoot, "org/yaml/snakeyaml/2.6/snakeyaml-2.6.jar");
        File preExistingNoSha = new File(localRoot, "org/yaml/nosha/1.0/nosha-1.0.jar");
        Files.createDirectories(preExistingWithSha.getParentFile().toPath());
        Files.createDirectories(preExistingNoSha.getParentFile().toPath());
        Files.write(preExistingWithSha.toPath(), jarBytes);
        Files.write(preExistingNoSha.toPath(), jarBytes);

        try (BootTestKit.RepoServer repo = new BootTestKit.RepoServer();
             java.util.jar.JarFile lockA = new java.util.jar.JarFile(preExistingWithSha);
             java.util.jar.JarFile lockB = new java.util.jar.JarFile(preExistingNoSha)) {
            assertNotNull(lockA.getJarEntry("demo/Locked.class"));
            assertNotNull(lockB.getJarEntry("demo/Locked.class"));

            repo.putWithSha1("/org/yaml/snakeyaml/2.6/snakeyaml-2.6.jar", jarBytes);
            repo.put("/org/yaml/nosha/1.0/nosha-1.0.jar", jarBytes);

            MavenRepository client = new MavenRepository(localRoot, Collections.singletonList(repo.url()));

            // 1. 远端有 .sha1：命中摘要直接补写 .sha1 复用原文件，不下载 JAR 本体、不触发 Windows 覆写锁冲突
            File resolvedA = client.fetch(Artifact.parse("org.yaml:snakeyaml:2.6"));
            assertEquals(preExistingWithSha, resolvedA);
            assertEquals(0, repo.hits("/org/yaml/snakeyaml/2.6/snakeyaml-2.6.jar"));
            assertTrue(new File(preExistingWithSha.getPath() + ".sha1").isFile());

            // 2. 远端无 .sha1：下载至临时文件比对内容一致后直接复用原文件，不覆写持锁文件
            File resolvedB = client.fetch(Artifact.parse("org.yaml:nosha:1.0"));
            assertEquals(preExistingNoSha, resolvedB);
            assertEquals(1, repo.hits("/org/yaml/nosha/1.0/nosha-1.0.jar"));
            assertTrue(new File(preExistingNoSha.getPath() + ".sha1").isFile());
        }
    }
}

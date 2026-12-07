package taboolib.boot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import taboolib.boot.MavenRepository.Artifact;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MavenRepositoryResolveTest {

    @TempDir
    Path tempDir;

    @Test
    void leafMissingPomSucceedsWhileRequiredPomErrorsFailFast() throws Exception {
        try (BootTestKit.RepoServer repo = new BootTestKit.RepoServer()) {
            byte[] dummy = BootTestKit.buildJar(tempDir, "demo.D", "package demo; public class D {}", null);

            // 裸 JAR 无附属 .pom 按无依赖放行；但如果同一坐标后续被当作 @pom / parent / BOM 请求则必须报错
            repo.putWithSha1("/org/example/jaronly/1.0/jaronly-1.0.jar", dummy);
            repo.putWithSha1("/org/example/uses-jaronly-parent/1.0/uses-jaronly-parent-1.0.jar", dummy);
            repo.putPom("/org/example/uses-jaronly-parent/1.0/uses-jaronly-parent-1.0.pom", "<project>"
                    + "<parent><groupId>org.example</groupId><artifactId>jaronly</artifactId><version>1.0</version></parent>"
                    + "</project>");

            // POM 500 / 损坏 XML / 非 project 根节点 / 未解析版本 / 未展开属性
            repo.status("/org/example/pom500/1.0/pom500-1.0.pom", 500);
            repo.putWithSha1("/org/example/pom500/1.0/pom500-1.0.jar", dummy);
            repo.putPom("/org/example/badxml/1.0/badxml-1.0.pom", "<project><broken");
            repo.putPom("/org/example/badroot/1.0/badroot-1.0.pom", "<notproject/>");
            repo.putPom("/org/example/nover/1.0/nover-1.0.pom", "<project><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>ghost</artifactId></dependency>"
                    + "</dependencies></project>");
            repo.putPom("/org/example/unexpanded/1.0/unexpanded-1.0.pom", "<project><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>ghost</artifactId><version>${missing.ver}</version></dependency>"
                    + "</dependencies></project>");

            // parent / BOM / relocation / 传递 type=pom 缺失 404
            repo.putPom("/org/example/orphan/1.0/orphan-1.0.pom", "<project>"
                    + "<parent><groupId>org.example</groupId><artifactId>missing-parent</artifactId><version>1.0</version></parent>"
                    + "</project>");
            repo.putPom("/org/example/badbom/1.0/badbom-1.0.pom", "<project><dependencyManagement><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>missing-bom</artifactId><version>1.0</version><type>pom</type><scope>import</scope></dependency>"
                    + "</dependencies></dependencyManagement></project>");
            repo.putPom("/org/example/badreloc/1.0/badreloc-1.0.pom", "<project><distributionManagement><relocation>"
                    + "<groupId>org.example</groupId><artifactId>missing-target</artifactId>"
                    + "</relocation></distributionManagement></project>");
            repo.putWithSha1("/org/example/badagg/1.0/badagg-1.0.jar", dummy);
            repo.putPom("/org/example/badagg/1.0/badagg-1.0.pom", "<project><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>missing-agg</artifactId><version>1.0</version><type>pom</type></dependency>"
                    + "</dependencies></project>");

            // 循环 parent / 循环 BOM / 循环 relocation
            repo.putPom("/org/example/cyc-parent/1.0/cyc-parent-1.0.pom", "<project>"
                    + "<parent><groupId>org.example</groupId><artifactId>cyc-parent</artifactId><version>1.0</version></parent>"
                    + "</project>");
            repo.putPom("/org/example/cyc-bom/1.0/cyc-bom-1.0.pom", "<project><dependencyManagement><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>cyc-bom</artifactId><version>1.0</version><type>pom</type><scope>import</scope></dependency>"
                    + "</dependencies></dependencyManagement></project>");
            repo.putPom("/org/example/cyc-rel/1.0/cyc-rel-1.0.pom", "<project><distributionManagement><relocation>"
                    + "<groupId>org.example</groupId><artifactId>cyc-rel</artifactId>"
                    + "</relocation></distributionManagement></project>");

            // POM 存在但主 JAR 缺失（验证 downloadSelected 并发下载失败正确透传 IOException）
            repo.putPom("/org/example/missing-jar/1.0/missing-jar-1.0.pom", "<project/>");

            MavenRepository stone = new MavenRepository(tempDir.resolve("repo-fail").toFile(), Collections.singletonList(repo.url()));

            Map<Artifact, File> jarOnly = stone.resolve(Collections.singletonList(Artifact.parse("org.example:jaronly:1.0")));
            assertEquals(1, jarOnly.size());
            assertTrue(jarOnly.values().iterator().next().isFile());

            // 根构件被 globalExcludes 直接排除时返回空映射
            assertTrue(stone.resolve(
                    Collections.singletonList(Artifact.parse("org.example:jaronly:1.0")),
                    new HashSet<>(Arrays.asList("org.example:*"))).isEmpty());

            // 命中已缓存 EMPTY_POM 后再作为 @pom 或 parent 查询仍必须报错
            assertThrows(IOException.class, () -> stone.resolve(Collections.singletonList(Artifact.parse("org.example:jaronly:1.0@pom"))));
            assertThrows(IOException.class, () -> stone.resolve(Collections.singletonList(Artifact.parse("org.example:uses-jaronly-parent:1.0"))));

            for (String bad : Arrays.asList(
                    "org.example:missing-jar:1.0",
                    "org.example:pom500:1.0",
                    "org.example:badxml:1.0",
                    "org.example:badroot:1.0",
                    "org.example:nover:1.0",
                    "org.example:unexpanded:1.0",
                    "org.example:orphan:1.0",
                    "org.example:badbom:1.0",
                    "org.example:badreloc:1.0",
                    "org.example:missing-agg:1.0@pom",
                    "org.example:badagg:1.0",
                    "org.example:cyc-parent:1.0",
                    "org.example:cyc-bom:1.0",
                    "org.example:cyc-rel:1.0"
            )) {
                assertThrows(IOException.class, () -> stone.resolve(Collections.singletonList(Artifact.parse(bad))),
                        "Expected IOException for " + bad);
            }
        }
    }

    @Test
    void diamondPathExclusionsPreserveExactPathSemanticsAndPruning() throws Exception {
        try (BootTestKit.RepoServer repo = new BootTestKit.RepoServer()) {
            byte[] dummy = BootTestKit.buildJar(tempDir, "demo.D", "package demo; public class D {}", null);

            // 反例：A -> M (排除 X)，B -> M (排除 Y)，M -> X -> Y；两条路径均不可达 Y，但 B 可达 X
            repo.putWithSha1("/org/example/a/1.0/a-1.0.jar", dummy);
            repo.putPom("/org/example/a/1.0/a-1.0.pom", "<project><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>m</artifactId><version>1.0</version>"
                    + "<exclusions><exclusion><groupId>org.example</groupId><artifactId>x</artifactId></exclusion></exclusions>"
                    + "</dependency></dependencies></project>");
            repo.putWithSha1("/org/example/b/1.0/b-1.0.jar", dummy);
            repo.putPom("/org/example/b/1.0/b-1.0.pom", "<project><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>m</artifactId><version>2.0</version>"
                    + "<exclusions><exclusion><groupId>org.example</groupId><artifactId>y</artifactId></exclusion></exclusions>"
                    + "</dependency></dependencies></project>");
            // C -> M (无排除)，验证更宽松路径覆盖并剪枝旧严格状态
            repo.putWithSha1("/org/example/c/1.0/c-1.0.jar", dummy);
            repo.putPom("/org/example/c/1.0/c-1.0.pom", "<project><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>m</artifactId><version>1.0</version></dependency>"
                    + "</dependencies></project>");

            for (String ver : Arrays.asList("1.0", "2.0")) {
                repo.putWithSha1("/org/example/m/" + ver + "/m-" + ver + ".jar", dummy);
                repo.putPom("/org/example/m/" + ver + "/m-" + ver + ".pom", "<project><dependencies>"
                        + "<dependency><groupId>org.example</groupId><artifactId>x</artifactId><version>1.0</version></dependency>"
                        + "</dependencies></project>");
            }
            repo.putWithSha1("/org/example/x/1.0/x-1.0.jar", dummy);
            repo.putPom("/org/example/x/1.0/x-1.0.pom", "<project><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>y</artifactId><version>1.0</version></dependency>"
                    + "</dependencies></project>");
            repo.putWithSha1("/org/example/y/1.0/y-1.0.jar", dummy);
            repo.putPom("/org/example/y/1.0/y-1.0.pom", "<project/>");

            MavenRepository stone = new MavenRepository(tempDir.resolve("repo-diamond").toFile(), Collections.singletonList(repo.url()));

            Map<Artifact, File> ab = stone.resolve(Arrays.asList(Artifact.parse("org.example:a:1.0"), Artifact.parse("org.example:b:1.0")));
            Map<Artifact, File> ba = stone.resolve(Arrays.asList(Artifact.parse("org.example:b:1.0"), Artifact.parse("org.example:a:1.0")));
            assertTrue(ab.containsKey(Artifact.parse("org.example:x:1.0")));
            assertFalse(ab.containsKey(Artifact.parse("org.example:y:1.0")));
            assertTrue(ab.containsKey(Artifact.parse("org.example:m:1.0")));
            assertTrue(ba.containsKey(Artifact.parse("org.example:x:1.0")));
            assertFalse(ba.containsKey(Artifact.parse("org.example:y:1.0")));
            assertTrue(ba.containsKey(Artifact.parse("org.example:m:2.0")));

            // 加入无排除路径 C 后，Y 可经 C -> M -> X -> Y 到达；以及 [C, A] 顺序下 A 的严格状态被 C 的空集直接剪枝
            Map<Artifact, File> abc = stone.resolve(Arrays.asList(
                    Artifact.parse("org.example:a:1.0"), Artifact.parse("org.example:b:1.0"), Artifact.parse("org.example:c:1.0")));
            Map<Artifact, File> ca = stone.resolve(Arrays.asList(
                    Artifact.parse("org.example:c:1.0"), Artifact.parse("org.example:a:1.0")));
            assertTrue(abc.containsKey(Artifact.parse("org.example:y:1.0")));
            assertTrue(ca.containsKey(Artifact.parse("org.example:y:1.0")));

            // 全局通配排除验证（group:*、*:name 与 *:*）
            Map<Artifact, File> exWildcard = stone.resolve(
                    Collections.singletonList(Artifact.parse("org.example:c:1.0")),
                    new HashSet<>(Arrays.asList("*:y")));
            assertTrue(exWildcard.containsKey(Artifact.parse("org.example:x:1.0")));
            assertFalse(exWildcard.containsKey(Artifact.parse("org.example:y:1.0")));

            // 测试局部通配排除覆盖剪枝：D 排除 org.example:* 覆盖 A 排除 org.example:x
            repo.putWithSha1("/org/example/d/1.0/d-1.0.jar", dummy);
            repo.putPom("/org/example/d/1.0/d-1.0.pom", "<project><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>m</artifactId><version>1.0</version>"
                    + "<exclusions><exclusion><groupId>org.example</groupId><artifactId>*</artifactId></exclusion></exclusions>"
                    + "</dependency></dependencies></project>");
            Map<Artifact, File> ad = stone.resolve(Arrays.asList(Artifact.parse("org.example:a:1.0"), Artifact.parse("org.example:d:1.0")));
            assertFalse(ad.containsKey(Artifact.parse("org.example:x:1.0")));
            Map<Artifact, File> da = stone.resolve(Arrays.asList(Artifact.parse("org.example:d:1.0"), Artifact.parse("org.example:a:1.0")));
            assertFalse(da.containsKey(Artifact.parse("org.example:x:1.0")));
        }
    }

    @Test
    void fullPomResolutionParentBomChainedRelocationMultiClassifierTypesAndVersionRanges() throws Exception {
        try (BootTestKit.RepoServer repo = new BootTestKit.RepoServer()) {
            byte[] dummy = BootTestKit.buildJar(tempDir, "demo.D", "package demo; public class D {}", null);

            repo.putPom("/org/example/parent-bom/1.0/parent-bom-1.0.pom", "<project><dependencyManagement><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>leaf</artifactId><version>1.0.0</version></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>managed-test</artifactId><version>1.0.0</version><scope>test</scope></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>managed-ex</artifactId><version>1.0.0</version>"
                    + "  <exclusions><exclusion><groupId>org.banned</groupId><artifactId>*</artifactId></exclusion></exclusions></dependency>"
                    + "</dependencies></dependencyManagement></project>");
            repo.putPom("/org/example/child-bom/1.0/child-bom-1.0.pom", "<project><dependencyManagement><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>leaf</artifactId><version>2.0.0</version></dependency>"
                    + "</dependencies></dependencyManagement></project>");

            repo.putPom("/org/example/parent/1.0/parent-1.0.pom", "<project>"
                    + "<properties><lib.base>1.2</lib.base><lib.ver>${lib.base}.0</lib.ver></properties>"
                    + "<dependencyManagement><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>parent-bom</artifactId><version>1.0</version><type>pom</type><scope>import</scope></dependency>"
                    + "</dependencies></dependencyManagement>"
                    + "<dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>parent-lib</artifactId><version>${lib.ver}</version></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>managed-test</artifactId></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>managed-ex</artifactId></dependency>"
                    + "</dependencies></project>");

            repo.putWithSha1("/org/example/root/1.0/root-1.0.jar", dummy);
            repo.putPom("/org/example/root/1.0/root-1.0.pom", "<project>"
                    + "<parent><groupId>org.example</groupId><artifactId>parent</artifactId><version>1.0</version></parent>"
                    + "<properties><lib.base>1.3</lib.base></properties>"
                    + "<dependencyManagement><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>child-bom</artifactId><version>1.0</version><type>pom</type><scope>import</scope></dependency>"
                    + "</dependencies></dependencyManagement>"
                    + "<dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>leaf</artifactId></dependency>"
                    + "<dependency><groupId>mysql</groupId><artifactId>mysql-connector-java</artifactId><version>8.0.33</version></dependency>"
                    + "<dependency><groupId>io.netty</groupId><artifactId>netty-epoll</artifactId><version>4.1.0</version><type>bundle</type></dependency>"
                    + "<dependency><groupId>io.netty</groupId><artifactId>netty-epoll</artifactId><version>4.1.0</version><classifier>linux-x86_64</classifier></dependency>"
                    + "<dependency><groupId>io.netty</groupId><artifactId>netty-epoll</artifactId><version>4.1.0</version><classifier>linux-aarch_64</classifier></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>test-util</artifactId><version>1.0</version><type>test-jar</type></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>extra-zip</artifactId><version>1</version><type>zip</type></dependency>"
                    + "<dependency><groupId>org.example</groupId></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>agg</artifactId><version>1.0</version><type>pom</type></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>ranged</artifactId><version>[1.0,2.0)</version></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>open-range</artifactId><version>(1.0,2.0]</version></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>unbounded</artifactId><version>[1.0,)</version></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>snap-range</artifactId><version>[1.0-SNAPSHOT,2.0-SNAPSHOT]</version></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>pinned</artifactId><version>[1.5.0]</version></dependency>"
                    + "<dependency><groupId>org.example</groupId><artifactId>opt-lib</artifactId><version>1.0</version><optional>true</optional></dependency>"
                    + "</dependencies></project>");

            // 链式 relocation：mysql:mysql-connector-java -> mid:reloc -> com.mysql:mysql-connector-j
            repo.putPom("/mysql/mysql-connector-java/8.0.33/mysql-connector-java-8.0.33.pom", "<project>"
                    + "<distributionManagement><relocation><groupId>mid</groupId><artifactId>reloc</artifactId></relocation></distributionManagement></project>");
            repo.putPom("/mid/reloc/8.0.33/reloc-8.0.33.pom", "<project>"
                    + "<distributionManagement><relocation><groupId>com.mysql</groupId><artifactId>mysql-connector-j</artifactId><version>${project.version}</version></relocation></distributionManagement></project>");
            repo.putPom("/com/mysql/mysql-connector-j/8.0.33/mysql-connector-j-8.0.33.pom", "<project/>");
            repo.putWithSha1("/com/mysql/mysql-connector-j/8.0.33/mysql-connector-j-8.0.33.jar", dummy);

            // managed-ex 依赖 org.banned:evil（应被 parent-bom 的 managed exclusions 过滤）
            repo.putPom("/org/example/managed-ex/1.0.0/managed-ex-1.0.0.pom", "<project><dependencies>"
                    + "<dependency><groupId>org.banned</groupId><artifactId>evil</artifactId><version>1.0</version></dependency>"
                    + "</dependencies></project>");
            repo.putWithSha1("/org/example/managed-ex/1.0.0/managed-ex-1.0.0.jar", dummy);

            // 聚合 POM
            repo.putPom("/org/example/agg/1.0/agg-1.0.pom", "<project><packaging>pom</packaging><dependencies>"
                    + "<dependency><groupId>org.example</groupId><artifactId>agg-child</artifactId><version>1.0</version></dependency>"
                    + "</dependencies></project>");

            // 版本范围元数据
            repo.putText("/org/example/ranged/maven-metadata.xml", "<metadata><versioning><versions>"
                    + "<version>0.9.0</version><version>1.2.0</version><version>1.8.5</version>"
                    + "<version>1.9.0-SNAPSHOT</version><version>2.0.0</version></versions></versioning></metadata>");
            repo.putText("/org/example/open-range/maven-metadata.xml", "<metadata><versioning><versions>"
                    + "<version>1.0</version><version>1.5</version><version>2.0</version><version>2.1</version>"
                    + "</versions></versioning></metadata>");
            repo.putText("/org/example/unbounded/maven-metadata.xml", "<metadata><versioning><versions>"
                    + "<version>1.0</version><version>2.5</version></versions></versioning></metadata>");
            repo.putText("/org/example/snap-range/maven-metadata.xml", "<metadata><versioning><versions>"
                    + "<version>1.5-SNAPSHOT</version></versions></versioning></metadata>");

            for (String coord : Arrays.asList(
                    "org.example:parent-lib:1.3.0",
                    "org.example:leaf:2.0.0",
                    "io.netty:netty-epoll:4.1.0",
                    "io.netty:netty-epoll:4.1.0:linux-x86_64",
                    "io.netty:netty-epoll:4.1.0:linux-aarch_64",
                    "org.example:test-util:1.0:tests",
                    "org.example:extra-zip:1@zip",
                    "org.example:agg-child:1.0",
                    "org.example:ranged:1.8.5",
                    "org.example:open-range:2.0",
                    "org.example:unbounded:2.5",
                    "org.example:snap-range:1.5-SNAPSHOT",
                    "org.example:pinned:1.5.0"
            )) {
                Artifact o = Artifact.parse(coord);
                repo.putPom("/" + o.path(o.version, "pom"), "<project/>");
                repo.putWithSha1("/" + o.path(), dummy);
            }

            MavenRepository stone = new MavenRepository(tempDir.resolve("repo-full").toFile(), Collections.singletonList(repo.url()));
            Map<Artifact, File> resolved = stone.resolve(Collections.singletonList(Artifact.parse("org.example:root:1.0")));

            Map<String, String> versions = new LinkedHashMap<>();
            for (Map.Entry<Artifact, File> e : resolved.entrySet()) {
                assertTrue(e.getValue().isFile());
                assertNotEquals("pom", e.getKey().ext);
                versions.put(e.getKey().key(), e.getKey().version);
            }
            assertEquals("1.0", versions.get("org.example:root:jar"));
            assertEquals("1.3.0", versions.get("org.example:parent-lib:jar"));
            assertEquals("2.0.0", versions.get("org.example:leaf:jar"));
            assertEquals("1.0.0", versions.get("org.example:managed-ex:jar"));
            assertEquals("8.0.33", versions.get("com.mysql:mysql-connector-j:jar"));
            assertEquals("4.1.0", versions.get("io.netty:netty-epoll:jar"));
            assertEquals("4.1.0", versions.get("io.netty:netty-epoll:jar:linux-x86_64"));
            assertEquals("4.1.0", versions.get("io.netty:netty-epoll:jar:linux-aarch_64"));
            assertEquals("1.0", versions.get("org.example:test-util:jar:tests"));
            assertEquals("1", versions.get("org.example:extra-zip:zip"));
            assertEquals("1.0", versions.get("org.example:agg-child:jar"));
            assertEquals("1.8.5", versions.get("org.example:ranged:jar"));
            assertEquals("2.0", versions.get("org.example:open-range:jar"));
            assertEquals("2.5", versions.get("org.example:unbounded:jar"));
            assertEquals("1.5-SNAPSHOT", versions.get("org.example:snap-range:jar"));
            assertEquals("1.5.0", versions.get("org.example:pinned:jar"));
            assertFalse(versions.containsKey("org.banned:evil:jar"));
            assertFalse(versions.containsKey("org.example:managed-test:jar"));
            assertFalse(versions.containsKey("org.example:opt-lib:jar"));
            assertEquals(16, versions.size());

            // 无匹配版本的范围与缺失版本元数据报错
            assertThrows(IOException.class, () -> stone.resolve(Collections.singletonList(Artifact.parse("org.example:ranged:[3.0,4.0)"))));
            assertThrows(IOException.class, () -> stone.resolve(Collections.singletonList(Artifact.parse("org.example:no-meta:[1.0,2.0)"))));
        }
    }
}

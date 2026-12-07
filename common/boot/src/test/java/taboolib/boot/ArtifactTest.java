package taboolib.boot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import taboolib.boot.MavenRepository.Artifact;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ArtifactTest {

    @TempDir
    Path tempDir;

    @Test
    void parseConstructorsConflictKeysAndPathFormatting() {
        Artifact simple = new Artifact("org.example", "demo", "1.0.0");
        assertEquals("org.example", simple.group);
        assertEquals("demo", simple.name);
        assertEquals("1.0.0", simple.version);
        assertNull(simple.classifier);
        assertEquals("jar", simple.ext);
        assertFalse(simple.isSnapshot());
        assertEquals("org.example:demo:jar", simple.key());
        assertEquals("org/example/demo/1.0.0", simple.versionDir());
        assertEquals("org/example/demo/1.0.0/demo-1.0.0.jar", simple.path());
        assertEquals("org.example:demo:1.0.0", simple.toString());

        Artifact snap = simple.withVersion("2.0.0-SNAPSHOT");
        assertTrue(snap.isSnapshot());
        assertEquals("org/example/demo/2.0.0-SNAPSHOT/demo-2.0.0-20261128.000000-1.jar",
                snap.path("2.0.0-20261128.000000-1", "jar"));

        Artifact withCls = Artifact.parse("org.example:demo:1.2.3:shaded@zip");
        assertEquals("shaded", withCls.classifier);
        assertEquals("zip", withCls.ext);
        assertEquals("org.example:demo:zip:shaded", withCls.key());
        assertEquals("org/example/demo/1.2.3/demo-1.2.3-shaded.zip", withCls.path());
        assertEquals("org.example:demo:1.2.3:shaded@zip", withCls.toString());

        // withExt("pom") 必须剥离 classifier，其余扩展名保留 classifier
        Artifact asPom = withCls.withExt("pom");
        assertNull(asPom.classifier);
        assertEquals("pom", asPom.ext);
        assertEquals("org/example/demo/1.2.3/demo-1.2.3.pom", asPom.path());
        assertEquals("shaded", withCls.withExt("jar").classifier);

        // 同坐标不同 classifier 冲突键不同
        Artifact epollMain = Artifact.parse("io.netty:netty-transport-native-epoll:4.1.115.Final");
        Artifact epollX64 = Artifact.parse("io.netty:netty-transport-native-epoll:4.1.115.Final:linux-x86_64");
        Artifact epollArm = Artifact.parse("io.netty:netty-transport-native-epoll:4.1.115.Final:linux-aarch_64");
        assertNotEquals(epollMain.key(), epollX64.key());
        assertNotEquals(epollX64.key(), epollArm.key());

        // 空 classifier / 空 ext 规整
        Artifact normalized = new Artifact("g", "a", "1", "", "");
        assertNull(normalized.classifier);
        assertEquals("jar", normalized.ext);

        // equals & hashCode（覆盖各字段不等分支）
        Artifact copy = Artifact.parse("org.example:demo:1.2.3:shaded@zip");
        assertEquals(withCls, withCls);
        assertEquals(withCls, copy);
        assertEquals(withCls.hashCode(), copy.hashCode());
        assertNotEquals(withCls, "not-an-ore");
        assertNotEquals(withCls, new Artifact("other", "demo", "1.2.3", "shaded", "zip"));
        assertNotEquals(withCls, new Artifact("org.example", "other", "1.2.3", "shaded", "zip"));
        assertNotEquals(withCls, new Artifact("org.example", "demo", "9.9.9", "shaded", "zip"));
        assertNotEquals(withCls, new Artifact("org.example", "demo", "1.2.3", "other", "zip"));
        assertNotEquals(withCls, new Artifact("org.example", "demo", "1.2.3", "shaded", "jar"));
        assertEquals("g:a:jar", Artifact.key("g", "a", "", ""));
    }

    @Test
    void invalidNotationsThrowIllegalArgument() {
        assertThrows(IllegalArgumentException.class, () -> Artifact.parse(null));
        assertThrows(IllegalArgumentException.class, () -> Artifact.parse("   "));
        assertThrows(IllegalArgumentException.class, () -> Artifact.parse("only:two"));
        assertThrows(IllegalArgumentException.class, () -> Artifact.parse("a:b:c:d:e"));
        assertThrows(IllegalArgumentException.class, () -> Artifact.parse(":name:1.0"));
        assertThrows(IllegalArgumentException.class, () -> Artifact.parse("group::1.0"));
        assertThrows(IllegalArgumentException.class, () -> Artifact.parse("group:name:"));
    }

    @Test
    void mavenComparableVersionSemantics() {
        // 相等与尾随零
        assertEquals(0, Artifact.compareVersion("1.0.0", "1.0.0"));
        assertEquals(0, Artifact.compareVersion("1.0", "1.0.0"));
        assertEquals(0, Artifact.compareVersion("1.0.0", "1.0"));
        assertEquals(0, Artifact.compareVersion("1.0.0-final", "1.0.0"));
        assertEquals(0, Artifact.compareVersion("1.0.0-ga", "1.0"));
        assertEquals(0, Artifact.compareVersion("1.0.0-release", "1.0.0"));
        assertEquals(0, Artifact.compareVersion("1.0.0-a1", "1.0.0-alpha1"));
        assertEquals(0, Artifact.compareVersion("1.0.0-b2", "1.0.0-beta2"));
        assertEquals(0, Artifact.compareVersion("1.0.0-m3", "1.0.0-milestone3"));
        assertEquals(0, Artifact.compareVersion("1.0.0-cr1", "1.0.0-rc1"));
        assertEquals(0, Artifact.compareVersion("01.002.0003", "1.2.3"));

        // 完整权重序：alpha < beta < milestone < rc < snapshot < release < sp < unknown
        String[] ordered = {
                "1.0.0-alpha1", "1.0.0-alpha2", "1.0.0-alpha10",
                "1.0.0-Beta1", "1.0.0-Beta2", "1.0.0-Beta10",
                "1.0.0-m1", "1.0.0-milestone2",
                "1.0.0-RC1", "1.0.0-RC2",
                "1.0.0-SNAPSHOT",
                "1.0.0",
                "1.0.0-sp1",
                "1.0.0-a",
                "1.0.0-jre",
                "1.0.0-xyz",
                "1.0.0.1",
                "1.0.1",
                "1.2.2",
                "1.2.10"
        };
        for (int i = 0; i < ordered.length; i++) {
            for (int j = i + 1; j < ordered.length; j++) {
                assertTrue(Artifact.compareVersion(ordered[i], ordered[j]) < 0,
                        ordered[i] + " should be < " + ordered[j]);
                assertTrue(Artifact.compareVersion(ordered[j], ordered[i]) > 0,
                        ordered[j] + " should be > " + ordered[i]);
            }
        }

        // 边界：短版本 vs 带非零数字段 / 字符串限定词 / 不跟数字的 a/b/m
        assertTrue(Artifact.compareVersion("1.0.1", "1.0") > 0);
        assertTrue(Artifact.compareVersion("1.0", "1.0.1") < 0);
        assertTrue(Artifact.compareVersion("1.0-1", "1.0-sp1") > 0);
        assertTrue(Artifact.compareVersion("1.0-sp1", "1.0-1") < 0);
        assertTrue(Artifact.compareVersion("2.0.0_beta_1", "2.0.0") < 0);
        assertTrue(Artifact.compareVersion("1.0-alpha", "1.0-a") < 0);
        assertTrue(Artifact.compareVersion("1.0-beta", "1.0-b") < 0);
        assertTrue(Artifact.compareVersion("1.0-milestone", "1.0-m") < 0);
        assertEquals(0, Artifact.compareVersion("1.0-0", "1.0"));
        assertEquals(0, Artifact.compareVersion("1.0", "1.0-0"));
    }

    @Test
    void sha1AndAtomicMoveCreateDirsAndReplaceExisting() throws Exception {
        byte[] data = "lodestone-payload".getBytes(StandardCharsets.UTF_8);
        File src = tempDir.resolve("src.bin").toFile();
        Files.write(src.toPath(), data);
        assertEquals(Artifact.sha1(data), Artifact.sha1(src));
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", Artifact.sha1("abc".getBytes(StandardCharsets.UTF_8)));
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", Artifact.sha1(new byte[0]));

        File dst = tempDir.resolve("nested/dir/target.bin").toFile();
        Artifact.atomicMove(src, dst);
        assertFalse(src.exists());
        assertTrue(dst.isFile());
        assertEquals(Artifact.sha1(data), Artifact.sha1(dst));

        // 原子覆盖已有目标文件
        byte[] data2 = "lodestone-v2".getBytes(StandardCharsets.UTF_8);
        File src2 = tempDir.resolve("src2.bin").toFile();
        Files.write(src2.toPath(), data2);
        Artifact.atomicMove(src2, dst);
        assertEquals(Artifact.sha1(data2), Artifact.sha1(dst));
    }
}

package taboolib.common.platform;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import taboolib.common.runtime.PluginContext;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link Plugin} 实例在多插件 {@link taboolib.common.runtime.PluginContext} 下的隔离与卸载释放测试。
 */
public class PluginContextIsolationTest {

    @TempDir
    Path tempDir;

    private PluginContext newContext(String id) {
        return new PluginContext(
                id, "1.0.0", tempDir.toFile(), null, getClass().getClassLoader(), new Object()
        );
    }

    @Test
    void testPluginInstanceIsolationAndCloseCleanup() {
        PluginContext a = newContext("Alpha");
        PluginContext b = newContext("Beta");
        Plugin pa = new Plugin() {};
        Plugin pb = new Plugin() {};
        Plugin.setInstance(pa, a);
        Plugin.setInstance(pb, b);

        assertSame(pa, Plugin.getInstance(a));
        assertSame(pb, Plugin.getInstance(b));
        assertThrows(IllegalStateException.class, () -> Plugin.setInstance(new Plugin() {}, a));

        a.close();
        assertNull(Plugin.getInstance(a));
        assertSame(pb, Plugin.getInstance(b));
        b.close();
    }
}

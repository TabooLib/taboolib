package taboolib.verification.common.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformService
import taboolib.common.platform.PlatformServices
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.Releasable
import taboolib.common.platform.function.allWorlds
import taboolib.common.platform.function.getIoService
import taboolib.common.platform.service.PlatformAdapter
import taboolib.common.platform.service.PlatformIO
import taboolib.common.runtime.ContextKey
import taboolib.common.util.Location
import taboolib.verification.common.CommonSandbox
import taboolib.verification.common.WithCommonSandbox
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * 合并覆盖核心生命周期调度、PluginContext/ScopedContext 隔离以及 PlatformFactory 服务注册与 Releasable 释放。
 */
@WithCommonSandbox
class CoreLifecycleAndServiceSpec {

    private val customKey = ContextKey.of<String>("verification.customKey")

    @PlatformService
    interface DemoService {
        fun owner(): String
    }

    @Test
    fun `lifecycle tasks run in strict priority order and stay isolated per PluginContext`(sandbox: CommonSandbox) {
        val alpha = sandbox.createPlugin("alpha")
        val beta = sandbox.createPlugin("beta")
        val log = ArrayList<String>()

        TabooLib.registerLifeCycleTask(LifeCycle.ENABLE, 10, { log += "alpha:p10" }, alpha.ctx)
        TabooLib.registerLifeCycleTask(LifeCycle.ENABLE, 0, { log += "alpha:p0" }, alpha.ctx)
        TabooLib.registerLifeCycleTask(LifeCycle.ENABLE, 5, { log += "alpha:p5" }, alpha.ctx)
        TabooLib.registerLifeCycleTask(LifeCycle.ENABLE, 0, { log += "beta:p0" }, beta.ctx)

        alpha.runLifeCycle(LifeCycle.ENABLE)
        assertEquals(listOf("alpha:p0", "alpha:p5", "alpha:p10"), log)

        beta.runLifeCycle(LifeCycle.ENABLE)
        assertEquals(listOf("alpha:p0", "alpha:p5", "alpha:p10", "beta:p0"), log)
    }

    @Test
    fun `nested ScopedContext switches cleanly and closing releases keys and closeables once`(sandbox: CommonSandbox) {
        val outer = sandbox.createPlugin("outer")
        val inner = sandbox.createPlugin("inner")
        val closedCount = AtomicInteger(0)
        outer.ctx.put(customKey, "outer-val")
        inner.ctx.put(customKey, "inner-val")
        outer.ctx.registerCloseable { closedCount.incrementAndGet() }

        outer.scoped {
            assertSame(outer.ctx, TabooLib.activeContext())
            assertEquals("outer-val", TabooLib.activeContext().get(customKey))
            inner.scoped {
                assertSame(inner.ctx, TabooLib.activeContext())
                assertEquals("inner-val", TabooLib.activeContext().get(customKey))
            }
            assertSame(outer.ctx, TabooLib.activeContext())
            assertEquals("outer-val", TabooLib.activeContext().get(customKey))
        }

        outer.ctx.close()
        outer.ctx.close() // idempotent
        assertEquals(1, closedCount.get())
        assertNull(outer.ctx.get(customKey))
        assertEquals("inner-val", inner.ctx.get(customKey))
    }

    @Test
    fun `PlatformFactory isolates services per context, returns null when absent, and releases Releasable once on DISABLE`(sandbox: CommonSandbox) {
        val alpha = sandbox.createPlugin("alpha")
        val beta = sandbox.createPlugin("beta")
        val empty = sandbox.createPlugin("empty")

        empty.scoped { assertNull(PlatformFactory.getServiceOrNull<DemoService>()) }

        val alphaSvc = object : DemoService { override fun owner() = "alpha" }
        val betaSvc = object : DemoService { override fun owner() = "beta" }
        PlatformFactory.registerService(DemoService::class.java.name, alphaSvc, alpha.ctx)
        PlatformFactory.registerService(DemoService::class.java.name, betaSvc, beta.ctx)

        val releases = AtomicInteger(0)
        val releasableBean = object : Releasable {
            override fun release() {
                releases.incrementAndGet()
            }
        }
        PlatformFactory.initContext(alpha.ctx)
        PlatformFactory.registerAPI("com.demo.ReleasableBean", releasableBean, alpha.ctx)

        alpha.scoped {
            assertSame(alphaSvc, PlatformFactory.getService<DemoService>())
            assertEquals("alpha", PlatformFactory.getService<DemoService>().owner())
        }
        beta.scoped {
            assertSame(betaSvc, PlatformFactory.getService<DemoService>())
            assertEquals("beta", PlatformFactory.getService<DemoService>().owner())
        }

        alpha.bootTo(LifeCycle.ACTIVE)
        assertEquals(0, releases.get())

        alpha.runLifeCycle(LifeCycle.DISABLE)
        assertEquals(1, releases.get())

        alpha.ctx.close()
        beta.scoped {
            assertNotNull(PlatformFactory.getServiceOrNull<DemoService>())
            assertEquals("beta", PlatformFactory.getService<DemoService>().owner())
        }
    }

    @Test
    fun `PlatformServices uses strong-typed slots, shared adapter fast path, and self-heals after scoped override closes`(sandbox: CommonSandbox) {
        val alpha = sandbox.createPlugin("alpha")
        val beta = sandbox.createPlugin("beta")
        val empty = sandbox.createPlugin("empty")

        fun stubIo(id: String) = object : PlatformIO {
            override val pluginId = id
            override val pluginVersion = "1.0.0"
            override val isPrimaryThread = true
            override fun <T> server(): T = error("stub")
            override fun info(vararg message: Any?) = Unit
            override fun severe(vararg message: Any?) = Unit
            override fun warning(vararg message: Any?) = Unit
            override fun releaseResourceFile(source: String, target: String, replace: Boolean) = File(target)
            override fun getJarFile() = File("$id.jar")
            override fun getDataFolder() = File(id)
            override fun getPlatformData() = emptyMap<String, Any>()
        }

        fun stubAdapter(worldName: String) = object : PlatformAdapter {
            override fun console(): ProxyCommandSender = error("stub")
            override fun onlinePlayers(): List<ProxyPlayer> = emptyList()
            override fun adaptPlayer(any: Any): ProxyPlayer = error("stub")
            override fun adaptCommandSender(any: Any): ProxyCommandSender = error("stub")
            override fun adaptLocation(any: Any): Location = error("stub")
            override fun platformLocation(location: Location): Any = error("stub")
            override fun allWorlds(): List<String> = listOf(worldName)
        }

        val ioA = stubIo("alpha")
        val ioB = stubIo("beta")
        val shared = stubAdapter("world-shared")
        PlatformFactory.bindPlatform(alpha.ctx, PlatformServices(io = ioA, adapter = shared), sharedAdapter = true)
        PlatformFactory.bindPlatform(beta.ctx, PlatformServices(io = ioB, adapter = shared), sharedAdapter = true)

        assertSame(ioA, getIoService(alpha.ctx))
        assertSame(ioB, getIoService(beta.ctx))
        assertSame(ioA, PlatformFactory.getService<PlatformIO>(alpha.ctx))
        assertSame(shared, PlatformFactory.getService<PlatformAdapter>(alpha.ctx))
        assertNull(PlatformFactory.getServiceOrNull<PlatformAdapter>(empty.ctx))

        // 无上下文作用域时，sharedAdapter 快路径依然可直接解析平台全局适配器
        assertEquals(listOf("world-shared"), allWorlds())

        // 显式按上下文覆写 PlatformAdapter：仅在 beta 生效，alpha 不受影响
        val mockBetaAdapter = stubAdapter("world-beta-mock")
        PlatformFactory.registerService<PlatformAdapter>(mockBetaAdapter, beta.ctx)
        beta.scoped { assertEquals(listOf("world-beta-mock"), allWorlds()) }
        alpha.scoped { assertEquals(listOf("world-shared"), allWorlds()) }

        // beta 关闭后，恢复为平台全局适配器，无作用域与 alpha 均命中 shared
        beta.ctx.close()
        assertEquals(listOf("world-shared"), allWorlds())
        alpha.scoped { assertEquals(listOf("world-shared"), allWorlds()) }
    }
}

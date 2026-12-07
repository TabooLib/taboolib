package taboolib.verification.module

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.tabooproject.reflex.ReflexClass
import taboolib.common.TabooLib
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.service.PlatformIO
import taboolib.module.configuration.*
import taboolib.verification.common.CommonSandbox
import taboolib.verification.common.WithCommonSandbox
import java.io.File
import java.lang.reflect.Proxy

@WithCommonSandbox
class ConfigNodeReloadSpec {

    class Holder {
        @Config("settings.yml") lateinit var config: Configuration
    }

    @ConfigNode(bind = "settings")
    class Options {
        @ConfigNode var displayName = "default"
    }

    @Test
    fun `foreign reload updates declaring instance and stops after owner closes`(sandbox: CommonSandbox) {
        val host = sandbox.createPlugin("owner")
        val peer = sandbox.createPlugin("peer")
        val file = File(sandbox.workDir, "settings.yml").apply { writeText("display-name: initial\n") }
        val io = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PlatformIO::class.java)) { _, method, _ ->
            check(method.name == "releaseResourceFile") { method.name }
            file
        } as PlatformIO
        PlatformFactory.registerService<PlatformIO>(io, host.ctx)
        val holder = Holder()
        val options = Options()
        val registry = TabooLib.getAwakenedClasses(host.ctx)
        registry[Holder::class.java.name] = holder
        registry[Options::class.java.name] = options
        host.scoped {
            val owner = ReflexClass.of(Holder::class.java)
            ConfigLoader().visit(owner.structure.fields.single(), owner)
            val nodes = ReflexClass.of(Options::class.java)
            ConfigNodeLoader().visit(nodes.structure.fields.single(), nodes)
        }
        assertEquals("initial", options.displayName)
        file.writeText("display-name: updated\n")
        peer.scoped { holder.config.reload() }
        assertEquals("updated", options.displayName)
        host.ctx.close()
        file.writeText("display-name: closed\n")
        peer.scoped { holder.config.reload() }
        assertEquals("updated", options.displayName)
    }
}

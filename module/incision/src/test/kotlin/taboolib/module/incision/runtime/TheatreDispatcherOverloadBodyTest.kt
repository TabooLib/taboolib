package taboolib.module.incision.runtime

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.objectweb.asm.Type
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.weaver.BodiesClassGenerator
import taboolib.module.incision.weaver.BridgeClassLoader

/**
 * Issue #740：同名重载在分批安装 / 部分卸载时，side-car 查找必须随织入代次更新，
 * 且负缓存不得遮蔽后续安装的重载。
 */
@DisplayName("TheatreDispatcher 同名重载 body 解析")
class TheatreDispatcherOverloadBodyTest {

    class OverloadFixture {
        var intCalls = 0
        var textCalls = 0

        fun measure(value: Int): Int {
            intCalls++
            return value * 3
        }

        fun measure(value: String): String {
            textCalls++
            return "<$value>"
        }
    }

    private val owner = Type.getInternalName(OverloadFixture::class.java)
    private val loader = OverloadFixture::class.java.classLoader
    private val intSig = MethodCoordinate(owner, "measure", "(I)I").signature
    private val textSig = MethodCoordinate(owner, "measure", "(Ljava/lang/String;)Ljava/lang/String;").signature
    private val defined = ArrayList<String>()

    private fun originalBytes(): ByteArray {
        val res = "/" + owner + ".class"
        return OverloadFixture::class.java.getResourceAsStream(res)!!.use { it.readBytes() }
    }

    /** 定义一代伴生类并以 owner 为单位绑定。 */
    private fun install(generation: String, vararg descs: String): String {
        val name = BridgeClassLoader.bodiesClassName(owner, generation)
        val bytes = BodiesClassGenerator.generate(
            originalBytes(), owner, descs.map { "measure" to it }.toSet(), name.replace('.', '/')
        )
        assertNotNull(bytes)
        BridgeClassLoader.INSTANCE.registerDelegate(loader)
        BridgeClassLoader.INSTANCE.defineBodies(name, bytes!!, loader)
        defined += name
        BodiesBindings.bindOwner(loader, owner, descs.associate { "$owner.measure$it" to name })
        return name
    }

    @AfterEach
    fun cleanup() {
        TheatreDispatcher.clear()
        defined.forEach { BridgeClassLoader.INSTANCE.unregisterBodies(it) }
    }

    @Test
    @DisplayName("分批安装、部分卸载与完全卸载时两个重载各自正确解析")
    fun stagedInstallAndPartialUninstall() {
        val target = OverloadFixture()

        // 1. 先只安装整数重载
        val gen1 = install("g1", "(I)I")
        assertNotNull(TheatreDispatcher.resolveBodyInvoker(intSig, loader))
        assertNull(TheatreDispatcher.resolveBodyInvoker(textSig, loader), "未安装的重载不应解析")

        // 2. 再安装字符串重载：新代次替换绑定，并刷新字符串重载的负缓存
        val gen2 = install("g2", "(I)I", "(Ljava/lang/String;)Ljava/lang/String;")
        assertNotEquals(gen1, gen2)
        val intBody = TheatreDispatcher.resolveBodyInvoker(intSig, loader)
        val textBody = TheatreDispatcher.resolveBodyInvoker(textSig, loader)
        assertNotNull(intBody)
        assertNotNull(textBody)
        assertEquals(gen2, intBody!!.declaringClass.name)
        assertEquals(21, intBody.invoke(null, target, arrayOf<Any?>(7)))
        assertEquals("<replacement>", textBody!!.invoke(null, target, arrayOf<Any?>("replacement")))
        assertEquals(1, target.intCalls)
        assertEquals(1, target.textCalls)
        // 旧代次已无签名引用，应从 BridgeClassLoader 索引移除
        assertEquals(false, BridgeClassLoader.INSTANCE.hasBodies(gen1))

        // 3. 卸载整数重载：字符串重载继续可用
        install("g3", "(Ljava/lang/String;)Ljava/lang/String;")
        assertNull(TheatreDispatcher.resolveBodyInvoker(intSig, loader))
        assertEquals("<x>", TheatreDispatcher.resolveBodyInvoker(textSig, loader)!!.invoke(null, target, arrayOf<Any?>("x")))
        assertEquals(1, target.intCalls)
        assertEquals(2, target.textCalls)

        // 4. 完全卸载后再安装
        BodiesBindings.unbindOwner(owner)
        assertNull(TheatreDispatcher.resolveBodyInvoker(intSig, loader))
        assertNull(TheatreDispatcher.resolveBodyInvoker(textSig, loader))
        install("g4", "(I)I", "(Ljava/lang/String;)Ljava/lang/String;")
        assertEquals(6, TheatreDispatcher.resolveBodyInvoker(intSig, loader)!!.invoke(null, target, arrayOf<Any?>(2)))
        assertEquals("<y>", TheatreDispatcher.resolveBodyInvoker(textSig, loader)!!.invoke(null, target, arrayOf<Any?>("y")))
    }
}

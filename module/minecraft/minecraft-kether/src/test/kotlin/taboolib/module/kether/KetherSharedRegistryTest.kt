package taboolib.module.kether

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import taboolib.common.TabooLib
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.library.kether.BlockReader
import taboolib.library.kether.QuestContext
import taboolib.library.kether.SimpleReader
import taboolib.module.kether.action.ActionProperty
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference

class KetherSharedRegistryTest {

    private class DummyBean(var label: String)

    private fun dummyReader(): SimpleReader {
        return SimpleReader(null, BlockReader("".toCharArray(), null, emptyList()), emptyList())
    }

    private fun dummyFrame(): QuestContext.Frame {
        return Proxy.newProxyInstance(
            QuestContext.Frame::class.java.classLoader,
            arrayOf(QuestContext.Frame::class.java)
        ) { _, _, _ -> null } as QuestContext.Frame
    }

    @Test
    fun testUnifiedRegistryContextPropagationUnloadAndOverrideSafety() {
        val ctxA = PluginContext(Any(), "PluginA", javaClass.classLoader)
        val ctxB = PluginContext(Any(), "PluginB", javaClass.classLoader)

        try {
            // 1. 内置动作（ownerCtx == null）全服可用且不随任何插件卸载
            Kether.registerAction(null, arrayOf("test_builtin_echo"), "kether", scriptParser {
                actionNow { "builtin" }
            })

            // 2. 插件 A 注册专属 namespace 动作、默认 kether 动作与 ScriptProperty（无需任何 shared 参数）
            val observedResolveCtx = AtomicReference<String?>()
            val observedProcessCtx = AtomicReference<String?>()
            val observedPropCtx = AtomicReference<String?>()

            ScopedContext.runWith(ctxA) {
                KetherLoader.registerParser(scriptParser {
                    observedResolveCtx.set(TabooLib.activeContextOrNull()?.pluginId)
                    actionNow {
                        observedProcessCtx.set(TabooLib.activeContextOrNull()?.pluginId)
                        "from-A"
                    }
                }, arrayOf("greet"), namespace = "alpha")

                KetherLoader.registerParser(scriptParser {
                    actionNow { "override-from-A" }
                }, arrayOf("contested_action"), namespace = "kether")

                KetherLoader.registerProperty(object : ScriptProperty<DummyBean>("dummy.alpha") {
                    override fun read(instance: DummyBean, key: String): Any? {
                        observedPropCtx.set(TabooLib.activeContextOrNull()?.pluginId)
                        return if (key == "label") instance.label else UNSUPPORTED
                    }

                    override fun write(instance: DummyBean, key: String, value: Any?): Boolean {
                        observedPropCtx.set(TabooLib.activeContextOrNull()?.pluginId)
                        if (key == "label") {
                            instance.label = value?.toString() ?: ""
                            return true
                        }
                        return false
                    }
                }, DummyBean::class.java)
            }

            // 3. 在插件 B 上下文中直接可见插件 A 的动作和属性，且执行时自动切回插件 A 的 ScopedContext
            ScopedContext.runWith(ctxB) {
                val parserOpt = Kether.scriptRegistry.getParser("greet", "alpha")
                assertTrue(parserOpt.isPresent, "Plugin B must immediately see Plugin A's action without shared flag")
                val action = parserOpt.get().resolve<Any>(dummyReader())
                assertEquals("PluginA", observedResolveCtx.get(), "resolve() must run under owner PluginA's context")

                val value = action.process(dummyFrame()).join()
                assertEquals("from-A", value)
                assertEquals("PluginA", observedProcessCtx.get(), "process() must run under owner PluginA's context")

                val bean = DummyBean("hello")
                assertEquals("hello", ActionProperty.getScriptProperty(bean, "label"))
                assertEquals("PluginA", observedPropCtx.get(), "ScriptProperty.read must run under owner PluginA's context")
                assertNull(ActionProperty.getScriptProperty(bean, "unknown_key"))

                // 4. 插件 B 覆盖同名动作 contested_action
                KetherLoader.registerParser(scriptParser {
                    actionNow { "override-from-B" }
                }, arrayOf("contested_action"), namespace = "kether")
            }

            // 5. 卸载插件 A：仅摘除仍归属 A 的动作/属性，不能误删内置动作或 B 已覆盖的动作
            ctxA.close()

            assertFalse(Kether.scriptRegistry.getParser("greet", "alpha").isPresent, "Plugin A's action must be removed on close")
            assertNull(ActionProperty.getScriptProperty(DummyBean("hello"), "label"), "Plugin A's property must be removed on close")
            assertTrue(Kether.scriptRegistry.getParser("test_builtin_echo", "kether").isPresent, "Built-in action must survive plugin unload")

            val contested = Kether.scriptRegistry.getParser("contested_action", "kether")
            assertTrue(contested.isPresent, "Plugin B's override must NOT be removed when Plugin A unloads")
            val contestedResult = ScopedContext.callWith(ctxB) {
                contested.get().resolve<Any>(dummyReader()).process(dummyFrame()).join()
            }
            assertEquals("override-from-B", contestedResult)
        } finally {
            ctxA.close()
            ctxB.close()
            Kether.removeAction("test_builtin_echo", "kether")
        }
    }
}

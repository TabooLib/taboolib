package taboolib.module.kether

import org.tabooproject.reflex.ClassMethod
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.inject.ClassVisitor
import taboolib.common.platform.Awake
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.asList
import java.util.concurrent.ConcurrentHashMap

/**
 * TabooLibKotlin
 * taboolib.module.kether.KetherLoader
 *
 * @author sky
 * @since 2021/2/6 3:33 下午
 */
@Awake
class KetherLoader : ClassVisitor(0) {

    override fun targetMethodAnnotations(): Set<String> = setOf(
        KetherParser::class.java.name,
        KetherProperty::class.java.name,
    )

    override fun visit(method: ClassMethod, owner: ReflexClass) {
        val ownerName = owner.name
        if (method.isAnnotationPresent(KetherParser::class.java) && method.result.name == SCRIPT_ACTION_PARSER_NAME) {
            val isBuiltIn = isBuiltInAction(ownerName)
            if (isBuiltIn && !visitedBuiltIns.add("parser:$ownerName#${method.name}")) {
                return
            }
            val annotation = method.getAnnotation(KetherParser::class.java)
            val value = annotation.property<Any>("value")?.asList()?.toTypedArray() ?: arrayOf()
            val namespace = annotation.property("namespace", "kether")
            val ownerCtx = if (isBuiltIn) null else TabooLib.activeContextOrNull()
            // 延迟到脚本首次解析该动作时再加载声明类、获取单例并调用 parser 工厂，避免开服阶段加载数百个未使用的 Kether 动作类
            val parser = lazyParser(ownerCtx, owner, method)
            if (isBuiltIn) {
                Kether.registerAction(null, value, namespace, parser)
            } else {
                registerParser(parser, value, namespace)
            }
        } else if (method.isAnnotationPresent(KetherProperty::class.java) && method.result.name == SCRIPT_PROPERTY_NAME) {
            val isBuiltIn = isBuiltInAction(ownerName)
            if (isBuiltIn && !visitedBuiltIns.add("property:$ownerName#${method.name}")) {
                return
            }
            val instance = findInstance(owner)
            val property = (if (instance == null) method.invokeStatic() else method.invoke(instance)) as ScriptProperty<*>
            val annotation = method.getAnnotation(KetherProperty::class.java)
            val bind = annotation.type("bind").instance ?: error("KetherProperty bind is null")
            if (isBuiltIn) {
                Kether.registerProperty(null, bind, property)
            } else {
                registerProperty(property, bind)
            }
        }
    }

    private fun isBuiltInAction(ownerName: String?): Boolean {
        if (ownerName == null || !ownerName.startsWith("taboolib.module.kether.action.")) {
            return false
        }
        val loader = KetherLoader::class.java.classLoader
        return loader.getResource(ownerName.replace('.', '/') + ".class") != null
    }

    private fun lazyParser(
        ownerCtx: PluginContext?,
        owner: ReflexClass,
        method: ClassMethod,
    ): ScriptActionParser<Any?> {
        var cached: ScriptActionParser<Any?>? = null
        val lock = Any()
        return ScriptActionParser {
            val delegate = cached ?: synchronized(lock) {
                cached ?: run {
                    val resolved = if (ownerCtx != null && !ownerCtx.isClosed) {
                        ScopedContext.callWith(ownerCtx) {
                            val instance = findInstance(owner)
                            @Suppress("UNCHECKED_CAST")
                            (if (instance == null) method.invokeStatic() else method.invoke(instance)) as ScriptActionParser<Any?>
                        }
                    } else {
                        // 共享核内置动作属于 CoreLayer，必须显式传入 CoreLayer 的 ClassFinder，
                        // 避免位于父层 DepsLayer 的 Reflex 默认用 DepsLayer 加载 CoreLayer 类而抛出 ClassNotFoundException
                        val coreLoader = KetherLoader::class.java.classLoader
                        val instance = if (TabooLib.activeContextOrNull() != null) {
                            findInstance(owner)
                        } else {
                            owner.getInstance { name -> Class.forName(name, false, coreLoader) }
                        }
                        @Suppress("UNCHECKED_CAST")
                        (if (instance == null) method.invokeStatic() else method.invoke(instance)) as ScriptActionParser<Any?>
                    }
                    cached = resolved
                    resolved
                }
            }
            delegate.resolve<Any?>(this)
        }
    }

    override fun getLifeCycle(): LifeCycle {
        return LifeCycle.LOAD
    }

    companion object {

        private val SCRIPT_ACTION_PARSER_NAME = ScriptActionParser::class.java.name
        private val SCRIPT_PROPERTY_NAME = ScriptProperty::class.java.name
        private val visitedBuiltIns = ConcurrentHashMap.newKeySet<String>()

        @Awake(LifeCycle.DISABLE)
        private fun cancel() {
            val ctx = TabooLib.activeContextOrNull()
            if (ctx != null) {
                Kether.cleanupContext(ctx)
            }
        }

        /** 注册 Parser（全服统一可见，自动绑定当前插件上下文与卸载生命周期） */
        @JvmOverloads
        fun registerParser(
            parser: ScriptActionParser<*>,
            name: Array<String>,
            namespace: String = "kether",
        ) {
            Kether.registerAction(TabooLib.activeContextOrNull(), name, namespace, parser)
        }

        /** 6.x 兼容重载：6.5 共享核下所有动作天然全服共享，忽略 [shared] 参数 */
        @Suppress("UNUSED_PARAMETER")
        @Deprecated(
            message = "6.5 共享核下所有 Kether 动作默认全服共享，请移除 shared 参数",
            replaceWith = ReplaceWith("registerParser(parser, name, namespace)"),
        )
        fun registerParser(
            parser: ScriptActionParser<*>,
            name: Array<String>,
            namespace: String = "kether",
            shared: Boolean,
        ) {
            registerParser(parser, name, namespace)
        }

        /** 注册 Property（全服统一可见，自动绑定当前插件上下文与卸载生命周期） */
        fun registerProperty(
            property: ScriptProperty<*>,
            bind: Class<*>,
        ) {
            Kether.registerProperty(TabooLib.activeContextOrNull(), bind, property)
        }

        /** 6.x 兼容重载：6.5 共享核下所有属性天然全服共享，忽略 [shared] 参数 */
        @Suppress("UNUSED_PARAMETER")
        @Deprecated(
            message = "6.5 共享核下所有 Kether 属性默认全服共享，请移除 shared 参数",
            replaceWith = ReplaceWith("registerProperty(property, bind)"),
        )
        fun registerProperty(
            property: ScriptProperty<*>,
            bind: Class<*>,
            shared: Boolean,
        ) {
            registerProperty(property, bind)
        }
    }
}

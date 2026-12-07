package taboolib.common.platform.command

import org.tabooproject.reflex.ClassAnnotation
import org.tabooproject.reflex.ClassField
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.inject.ClassVisitor
import taboolib.common.platform.Awake
import taboolib.common.platform.command.component.CommandBase
import taboolib.common.platform.command.component.CommandComponent
import taboolib.common.platform.command.component.ExecuteContext
import taboolib.common.runtime.ScopedContext

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class CommandHeader(
    val name: String,
    val aliases: Array<String> = [],
    val description: String = "",
    val usage: String = "",
    val permission: String = "",
    val permissionMessage: String = "",
    val permissionDefault: PermissionDefault = PermissionDefault.OP,
    val newParser: Boolean = false,
)

@Target(AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
annotation class CommandBody(
    val aliases: Array<String> = [],
    val optional: Boolean = false,
    val permission: String = "",
    val permissionDefault: PermissionDefault = PermissionDefault.OP,
    val hidden: Boolean = false,
    val description: String = "",
)

fun mainCommand(func: CommandBase.() -> Unit): SimpleCommandMain {
    return SimpleCommandMain(func)
}

fun subCommand(func: CommandComponent.() -> Unit): SimpleCommandBody {
    return SimpleCommandBody(func)
}

inline fun <reified T> subCommandExec(crossinline func: ExecuteContext<T>.() -> Unit): SimpleCommandBody {
    return SimpleCommandBody { exec<T> { func() } }
}

class SimpleCommandMain(val func: CommandBase.() -> Unit = {})

class SimpleCommandBody(val func: CommandComponent.() -> Unit = {}) {

    var name = ""
    var aliases = emptyArray<String>()
    var optional = false
    var permission = ""
    var permissionDefault: PermissionDefault = PermissionDefault.OP
    var hidden = false
    var description = ""
    val children = ArrayList<SimpleCommandBody>()

    override fun toString(): String {
        return "SimpleCommandBody(name='$name', children=$children)"
    }
}

@Awake
class SimpleCommandRegister : ClassVisitor(0) {

    override fun targetClassAnnotations(): Set<String> = setOf(CommandHeader::class.java.name)

    override fun visitEnd(clazz: ReflexClass) {
        val header = clazz.getAnnotationIfPresent(CommandHeader::class.java) ?: return
        // 直接从 ASM 注解元数据读取顶层子命令权限，避免 ENABLE 阶段触发根命令类与全部子命令容器的类加载和实例化
        val permissionChildren = LinkedHashMap<String, PermissionDefault>()
        for (field in clazz.structure.fields) {
            val annotation = field.getAnnotationIfPresent(CommandBody::class.java) ?: continue
            val perm = annotation.property("permission", "")
            if (perm.isNotEmpty()) {
                permissionChildren[perm] = annotation.enum("permissionDefault", PermissionDefault.OP)
            }
        }
        val ownerCtx = TabooLib.activeContext()
        val resolvedTree = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            val build = {
                val instance by lazy(LazyThreadSafetyMode.NONE) { findInstance(clazz) }
                var main: SimpleCommandMain? = null
                val bodies = ArrayList<SimpleCommandBody>()
                for (field in clazz.structure.fields) {
                    val annotation = field.getAnnotationIfPresent(CommandBody::class.java) ?: continue
                    val value = field.get(if (field.isStatic) null else instance)
                    val type = field.fieldType
                    if (type == SimpleCommandMain::class.java) {
                        main = value as SimpleCommandMain
                    } else {
                        bodies += loadBody(field, annotation, type, value)
                    }
                }
                main to bodies
            }
            if (!ownerCtx.isClosed) ScopedContext.callWith(ownerCtx, build) else build()
        }
        // 注册命令（命令树延迟到首次执行或补全时构建）
        command(
            name = header.property("name", ""), aliases = header.list("aliases"),
            description = header.property("description", ""), usage = header.property("usage", ""),
            permission = header.property("permission", ""), permissionMessage = header.property("permissionMessage", ""),
            permissionDefault = header.enum("permissionDefault", PermissionDefault.OP), permissionChildren = permissionChildren,
            newParser = header.property("newParser", false), ctx = ownerCtx,
        ) {
            val (main, bodies) = resolvedTree.value
            main?.func?.invoke(this)
            bodies.forEach { register(it, this) }
        }
    }

    private fun loadBody(field: ClassField, annotation: ClassAnnotation, type: Class<*>, value: Any?): SimpleCommandBody {
        val body = if (type == SimpleCommandBody::class.java) {
            val template = value as SimpleCommandBody
            SimpleCommandBody(template.func).also { it.children.addAll(template.children) }
        } else {
            SimpleCommandBody().apply {
                // 向下搜索字段
                for (child in ReflexClass.of(type).structure.fields) {
                    val metadata = child.getAnnotationIfPresent(CommandBody::class.java) ?: continue
                    val childType = child.fieldType
                    if (childType != SimpleCommandMain::class.java) {
                        children += loadBody(child, metadata, childType, child.get(value))
                    }
                }
            }
        }
        return body.apply {
            name = field.name
            aliases = annotation.list<String>("aliases").toTypedArray()
            optional = annotation.property("optional", false)
            permission = annotation.property("permission", "")
            permissionDefault = annotation.enum("permissionDefault", PermissionDefault.OP)
            hidden = annotation.property("hidden", false)
            description = annotation.property("description", "")
        }
    }

    private fun register(body: SimpleCommandBody, component: CommandComponent) {
        component.literal(body.name, *body.aliases, optional = body.optional, permission = body.permission, hidden = body.hidden, description = body.description) {
            if (body.children.isEmpty()) body.func(this) else body.children.forEach { register(it, this) }
        }
    }

    override fun getLifeCycle(): LifeCycle = LifeCycle.ENABLE
}

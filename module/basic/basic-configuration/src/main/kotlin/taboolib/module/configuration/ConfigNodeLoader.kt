package taboolib.module.configuration

import org.tabooproject.reflex.ClassField
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.inject.ClassVisitor
import taboolib.common.platform.Awake
import taboolib.common.platform.function.warning
import taboolib.common.util.*
import taboolib.common5.Coerce

@Awake
class ConfigNodeLoader : ClassVisitor(2) {

    override fun targetFieldAnnotations(): Set<String> = setOf(ConfigNode::class.java.name)

    override fun visit(field: ClassField, owner: ReflexClass) {
        val node = field.getAnnotationIfPresent(ConfigNode::class.java) ?: return
        var bind = node.property("bind", "")
        // 获取默认文件名称
        if (bind.isEmpty() || bind == "config.yml") {
            bind = owner.getAnnotationIfPresent(ConfigNode::class.java)?.property("bind") ?: "config.yml"
        }
        // 自动补全后缀
        if ('.' !in bind) bind = "$bind.yml"
        val file = ConfigLoader.filesFor(TabooLib.activeContext())[bind]
        if (file == null) {
            warning(
                """
                    $bind 没有定义: $field
                    $bind not defined: $field
                """.t()
            )
            return
        }
        // 绑定的节点
        val key = node.property("value", "").ifEmpty { field.name.substringBefore('$').toNode() }
        val instance = if (field.isStatic) null else findInstance(owner)
        val type = field.fieldType
        file.bind(field) {
            val data = file.configuration[key]
            if (data == null) {
                warning(
                    """
                        $bind 中未找到 $key 节点。
                        $key not found in $bind.
                    """.t()
                )
            } else if (type == ConfigNodeTransfer::class.java) {
                // 类型转换工具
                (field.get(instance) as ConfigNodeTransfer<*, *>).reset(data)
            } else {
                // 基本类型转换
                field.set(instance, when (type) {
                    Integer::class.java -> Coerce.toInteger(data)
                    Character::class.java -> Coerce.toChar(data)
                    JavaByte::class.java -> Coerce.toByte(data)
                    JavaLong::class.java -> Coerce.toLong(data)
                    JavaDouble::class.java -> Coerce.toDouble(data)
                    JavaFloat::class.java -> Coerce.toFloat(data)
                    JavaShort::class.java -> Coerce.toShort(data)
                    JavaBoolean::class.java -> Coerce.toBoolean(data)
                    else -> data
                })
            }
        }
    }

    override fun getLifeCycle(): LifeCycle = LifeCycle.INIT

    fun String.toNode(): String = buildString(length) {
        for (c in this@toNode) {
            if (c.isUpperCase()) append('-').append(c.lowercase()) else append(c)
        }
    }
}

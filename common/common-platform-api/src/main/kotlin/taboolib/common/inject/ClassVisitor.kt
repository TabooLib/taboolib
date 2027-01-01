package taboolib.common.inject

import org.tabooproject.reflex.ClassField
import org.tabooproject.reflex.ClassMethod
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.TabooLib

/**
 * TabooLib
 * taboolib.common.inject.ClassVisitor
 *
 * @author sky
 * @since 2021/8/14 12:18 上午
 */
abstract class ClassVisitor @JvmOverloads constructor(val priority: Byte = 0) {

    /** 获取生命周期。 */
    abstract fun getLifeCycle(): LifeCycle

    /**
     * 声明本 Visitor 关心的类级注解全限定名集合（任一命中即从编译期索引精准投递）。
     * 与 [targetFieldAnnotations]、[targetMethodAnnotations]、[targetSuperTypes] 均为空时，
     * 遍历索引中的全部候选类（100% 兼容既有自定义 [ClassVisitor]；未显式覆写 [allowFullScan] 时在注册期打印一次告警）。
     */
    open fun targetClassAnnotations(): Set<String> {
        return emptySet()
    }

    /** 声明本 Visitor 关心的字段级注解全限定名集合（任一命中即投递）。 */
    open fun targetFieldAnnotations(): Set<String> {
        return emptySet()
    }

    /** 声明本 Visitor 关心的方法级注解全限定名集合（任一命中即投递）。 */
    open fun targetMethodAnnotations(): Set<String> {
        return emptySet()
    }

    /** 声明本 Visitor 关心的父类或接口全限定名集合（任一直接或间接子类命中即投递）。 */
    open fun targetSuperTypes(): Set<String> {
        return emptySet()
    }

    /**
     * 是否显式允许在未声明任何 `target*` 过滤条件时遍历全部索引候选类。
     * 默认返回 `false`：行为仍回退为全索引遍历以保持向后兼容，但在注册时按 Visitor 类名去重打印一次告警。
     */
    open fun allowFullScan(): Boolean {
        return false
    }

    fun hasTargetFilter(): Boolean {
        return targetClassAnnotations().isNotEmpty() || targetFieldAnnotations().isNotEmpty() || targetMethodAnnotations().isNotEmpty() || targetSuperTypes().isNotEmpty()
    }

    /** 当类开始加载时。 */
    open fun visitStart(clazz: ReflexClass) {}

    /** 当类结束加载时。 */
    open fun visitEnd(clazz: ReflexClass) {}

    /** 当字段加载时。 */
    open fun visit(field: ClassField, owner: ReflexClass) {}

    /** 当方法加载时。 */
    open fun visit(method: ClassMethod, owner: ReflexClass) {}

    companion object {

        /**
         * 查找 ReflexClass 的实例：
         * 1. 从 `TabooLib.getAwakenedClasses()` 中查找
         * 2. 从 Kotlin 伴生类和单例类中查找
         */
        @JvmStatic
        fun findInstance(rClass: ReflexClass): Any? {
            val ctx = TabooLib.activeContext()
            TabooLib.getAwakenedClasses(ctx)[rClass.name]?.let { return it }
            val loader = ctx.pluginClassLoader
            if (loader != null) {
                return rClass.getInstance { name ->
                    try {
                        Class.forName(name, false, loader)
                    } catch (e: ClassNotFoundException) {
                        throw IllegalStateException(e)
                    }
                }
            }
            val coreLoader = ClassVisitor::class.java.classLoader
            return rClass.getInstance { name ->
                try {
                    Class.forName(name, false, coreLoader)
                } catch (e: ClassNotFoundException) {
                    throw IllegalStateException(e)
                }
            }
        }
    }
}

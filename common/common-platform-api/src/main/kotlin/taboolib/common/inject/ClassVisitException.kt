package taboolib.common.inject

import org.tabooproject.reflex.ClassField
import org.tabooproject.reflex.ClassMethod
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle

/**
 * TabooLib
 * taboolib.common.inject.ClassVisitException
 *
 * @author 坏黑
 * @since 2022/8/5 20:27
 */
class ClassVisitException : RuntimeException {

    constructor(clazz: Class<*>, cause: Throwable) : super(clazz.toString(), cause)

    constructor(clazz: ReflexClass, group: VisitorGroup, lifeCycle: LifeCycle?, cause: Throwable) :
        super("$clazz: $group ($lifeCycle)", cause)

    constructor(clazz: ReflexClass, group: VisitorGroup, lifeCycle: LifeCycle?, field: ClassField, cause: Throwable) :
        super("$clazz#${field.name}: $group ($lifeCycle)", cause)

    constructor(clazz: ReflexClass, group: VisitorGroup, lifeCycle: LifeCycle?, method: ClassMethod, cause: Throwable) :
        super("$clazz#${method.name}: $group ($lifeCycle)", cause)
}

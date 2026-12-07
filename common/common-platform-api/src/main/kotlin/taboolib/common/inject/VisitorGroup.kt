package taboolib.common.inject

import taboolib.common.LifeCycle
import java.util.concurrent.CopyOnWriteArrayList

/**
 * TabooLib
 * taboolib.common.inject.VisitorGroup
 *
 * @author sky
 * @since 2021/8/14 12:18 上午
 */
class VisitorGroup(val priority: Byte) {

    /** 获取所有依赖注入接口。 */
    val all: MutableList<ClassVisitor> = CopyOnWriteArrayList()

    /** 通过生命周期获取所有依赖注入接口。 */
    operator fun get(lifeCycle: LifeCycle?): List<ClassVisitor> {
        return all.filter { lifeCycle == null || lifeCycle == it.getLifeCycle() }
    }

    override fun toString(): String {
        return "VisitorGroup{priority=$priority, list=$all}"
    }
}

package taboolib.common.inject

import org.tabooproject.reflex.ReflexClass

/**
 * 支持按阶段批量访问命中类的 [ClassVisitor] 扩展接口：
 * 需要在逐个类注入前先做并行预读（如批量并发解析配置文件）的 Visitor 可实现此接口，并在作用域结束时清理临时状态。
 */
interface BatchClassVisitor {

    fun visitAll(classes: List<ReflexClass>, visit: (ReflexClass) -> Unit)
}

package taboolib.common.inject

import org.tabooproject.reflex.index.ClassIndex
import java.util.ArrayDeque

/** 对共享核心和插件本体分别查询；插件的同名条目完整覆盖核心条目（包括注解与继承边）。 */
internal class ContextClassIndex(val core: ClassIndex, val plugin: ClassIndex) {

    val merged by lazy { ClassIndex.merge(core, plugin) }

    private inline fun query(select: (ClassIndex) -> Set<String>): Set<String> {
        val base = select(core)
        val local = select(plugin)
        if (base.isEmpty()) return local
        if (plugin.isEmpty()) return base
        if (local.isEmpty() && base.none { it in plugin }) return base
        return base.filterTo(LinkedHashSet()) { it !in plugin }.apply { addAll(local) }
    }

    operator fun contains(className: String): Boolean {
        return className in plugin || className in core
    }

    val allClassNames get() = query { it.allClassNames }
    fun classesWithClassAnnotation(name: String): Set<String> {
        return query { it.classesWithClassAnnotation(name) }
    }

    fun classesWithFieldAnnotation(name: String): Set<String> {
        return query { it.classesWithFieldAnnotation(name) }
    }

    fun classesWithMethodAnnotation(name: String): Set<String> {
        return query { it.classesWithMethodAnnotation(name) }
    }

    fun directSubTypesOf(name: String): Set<String> {
        return query { it.directSubTypesOf(name) }
    }

    fun subTypesOf(name: String): Set<String> {
        val found = LinkedHashSet<String>()
        val queue = ArrayDeque(directSubTypesOf(name))
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (found.add(current)) queue.addAll(directSubTypesOf(current))
        }
        return found
    }

    fun selectTargets(visitor: ClassVisitor): Collection<String> {
        val clsAnnos = visitor.targetClassAnnotations()
        val fldAnnos = visitor.targetFieldAnnotations()
        val mtdAnnos = visitor.targetMethodAnnotations()
        val superTypes = visitor.targetSuperTypes()
        val total = clsAnnos.size + fldAnnos.size + mtdAnnos.size + superTypes.size
        if (total == 0) return allClassNames
        if (total == 1) {
            return when {
                clsAnnos.size == 1 -> classesWithClassAnnotation(clsAnnos.first())
                fldAnnos.size == 1 -> classesWithFieldAnnotation(fldAnnos.first())
                mtdAnnos.size == 1 -> classesWithMethodAnnotation(mtdAnnos.first())
                else -> subTypesOf(superTypes.first())
            }
        }
        return LinkedHashSet<String>().apply {
            clsAnnos.forEach { addAll(classesWithClassAnnotation(it)) }
            fldAnnos.forEach { addAll(classesWithFieldAnnotation(it)) }
            mtdAnnos.forEach { addAll(classesWithMethodAnnotation(it)) }
            superTypes.forEach { addAll(subTypesOf(it)) }
        }
    }

    fun matches(className: String, visitor: ClassVisitor): Boolean {
        if (!visitor.hasTargetFilter()) return true
        return className in selectTargets(visitor)
    }
}

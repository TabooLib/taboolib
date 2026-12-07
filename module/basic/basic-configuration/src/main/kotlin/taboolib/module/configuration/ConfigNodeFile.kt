package taboolib.module.configuration

import org.tabooproject.reflex.ClassField
import java.io.File

class ConfigNodeFile(val configuration: Configuration, val file: File) {

    private val bindings = LinkedHashMap<ClassField, () -> Unit>()

    @Synchronized
    internal fun bind(field: ClassField, apply: () -> Unit) {
        bindings[field] = apply
        apply()
    }

    @Synchronized
    internal fun reloadNodes() {
        bindings.values.forEach { it() }
    }
}
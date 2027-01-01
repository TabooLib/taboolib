package taboolib.common.light

import org.tabooproject.reflex.index.ClassIndex
import java.io.File

class PreparedLightPlugin(
    val stagedJar: File? = null,
    val stageError: Throwable? = null,
    val ownClasses: Set<String>? = null,
    val classIndex: ClassIndex? = null,
    val reflexCacheBytes: ByteArray? = null,
) {
    var consumed: Boolean = false
}

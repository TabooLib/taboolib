package taboolib.module.lang

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * TabooLib
 * taboolib.module.lang.LanguageFile
 *
 * @author sky
 * @since 2021/6/18 11:04 下午
 */
class LanguageFile(val file: File, val nodes: ConcurrentHashMap<String, Type>) {

    constructor(file: File, nodes: Map<String, Type>) : this(file, ConcurrentHashMap(nodes))
}
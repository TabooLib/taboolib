package taboolib.module.nms.remap

/**
 * TabooLib
 * taboolib.module.nms.remap.RefRemapper
 *
 * 只有 Paper 1.20.6+ 才会启用该类
 *
 * @author sky
 * @since 2021/6/18 5:43 下午
 */
@Suppress("DuplicatedCode")
class RemapReflexPaper : RemapReflex() {

    override fun field(name: String, field: String): String {
        if (!isRemappableClass(name)) return field
        val namespace = "$name#$field"
        return if (fieldRemapCacheMap.containsKey(namespace)) {
            fieldRemapCacheMap[namespace]!!
        } else {
            val (spigotName, mojangName) = matchName(name)
            if (spigotName == null || mojangName == null) {
                saveField(namespace, field, field)
                return field
            }
            // 还原（O(1) 按类名索引，零中间对象分配）
            val obf = spigotMapping.findFieldMojang(spigotName, field, matchMojangToo = true)
            // 重映射
            val deobf = if (obf != null) paperMapping.findFieldTranslate(mojangName, obf) ?: field else field
            saveField(namespace, field, deobf)
            deobf
        }
    }

    override fun method(name: String, method: String, vararg parameter: Any?): String {
        if (!isRemappableClass(name)) return method
        val namespace = "$name#$method(${parameter.joinToString(",") { it?.javaClass?.name.toString() }})"
        return if (methodRemapCacheMap.containsKey(namespace)) {
            methodRemapCacheMap[namespace]!!
        } else {
            val (spigotName, mojangName) = matchName(name)
            if (spigotName == null || mojangName == null) {
                saveMethod(namespace, method, method, null)
                return method
            }
            val pArray: Array<Any?> = arrayOf(*parameter)
            // 还原（O(1) 按类名索引，零中间对象分配）
            val findObf = spigotMapping.findMethodByName(spigotName, method, matchMojangToo = true) { desc ->
                RemapHelper.checkParameterType(pArray, desc)
            }
            val obf = findObf?.mojangName ?: method
            // 重映射
            val findDeobf = paperMapping.findMethodByMojang(mojangName, obf) { desc ->
                RemapHelper.checkParameterType(pArray, desc)
            }
            val deobf = findDeobf?.translateName ?: method
            saveMethod(namespace, method, deobf, "${findObf?.descriptor}->${findDeobf?.descriptor} (${parameter.joinToString(",") { p -> p?.javaClass?.name.toString() }})")
            deobf
        }
    }
}
package taboolib.common.util

/**
 * 将任意对象转换为字符串列表
 * 
 * 根据对象类型进行不同的转换:
 * - 如果是数组，将每个元素转为字符串
 * - 如果是可迭代对象，将每个元素转为字符串
 * - 其他情况，将对象转为字符串并按行分割
 *
 * @receiver 任意对象
 * @return 转换后的字符串列表
 */
fun Any.asList(): List<String> {
    return when (this) {
        is Array<*> -> map { it.toString() }
        is Iterable<*> -> map { it.toString() }
        else -> toString().lines()
    }
}

/**
 * 安全的写入元素
 *
 * @param index 下标
 * @param element 元素
 * @param def 若写入位置之前存在空缺，则写入该默认值
 */
fun <T> MutableList<T>.setSafely(index: Int, element: T, def: T) {
    while (index >= size) {
        add(def)
    }
    this[index] = element
}

/**
 * 安全的插入元素
 *
 * @param index 下标
 * @param element 元素
 * @param def 若写入位置之前存在空缺，则写入该默认值
 */
fun <T> MutableList<T>.addSafely(index: Int, element: T, def: T) {
    while (index >= size) {
        add(def)
    }
    add(index, element)
}

/**
 * 根据条件删除元素并返回
 *
 * @param con 匹配条件
 * @return 返回被删除的元素
 *
 * @author Neon -老廖
 */
inline fun <T> MutableCollection<T>.removeAndBackIf(con: (T) -> Boolean): List<T> {
    if (isEmpty()) {
        return emptyList()
    }
    // 没有匹配元素时应该返回更轻的空列表
    var b: MutableList<T>? = null
    val i = this.iterator()
    while (i.hasNext()) {
        val a = i.next()
        if (a != null && con(a)) {
            if (b == null) {
                b = mutableListOf()
            }
            b.add(a)
            i.remove()
        }
    }
    return b ?: emptyList()
}
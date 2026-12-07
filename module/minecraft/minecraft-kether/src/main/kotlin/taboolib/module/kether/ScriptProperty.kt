package taboolib.module.kether

/**
 * TabooLib
 * taboolib.module.kether.ScriptProperty
 *
 * @author sky
 * @since 2021/8/9 12:24 上午
 */
abstract class ScriptProperty<T>(val id: String) {

    /**
     * 读取属性值；若当前 [key] 不受支持则返回 [UNSUPPORTED]。
     */
    abstract fun read(instance: T, key: String): Any?

    /**
     * 写入属性值；若当前 [key] 不受支持则返回 `false`。
     */
    abstract fun write(instance: T, key: String, value: Any?): Boolean

    companion object {

        /** 表示属性处理器不支持该 key 的哨兵值，与合法的 `null` 属性值区分。 */
        @JvmField
        val UNSUPPORTED: Any = Any()
    }
}

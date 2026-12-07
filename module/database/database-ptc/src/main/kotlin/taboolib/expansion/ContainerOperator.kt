package taboolib.expansion

import taboolib.module.database.*
import java.sql.ResultSet
import java.util.*
import javax.sql.DataSource

/**
 * 持久化容器表操作器基类。
 *
 * 同时兼容传统 Map / 扁平容器（`container(...)` / `flatContainer(...)`）与实体 ORM 容器（`new<T>()`）。
 */
abstract class ContainerOperator {

    abstract val table: Table<*, *>

    abstract val dataSource: DataSource

    // ==================== 传统 Map / 扁平容器接口 ====================

    open fun keys(uniqueId: UUID): List<String> = error("Not supported in object container")

    open operator fun get(uniqueId: UUID): Map<String, Any?> = error("Not supported in object container")

    open operator fun get(uniqueId: UUID, vararg rows: String): Map<String, Any?> = error("Not supported in object container")

    open operator fun set(uniqueId: UUID, map: Map<String, Any?>): Unit = error("Not supported in object container")

    open fun select(filter: Filter.() -> Unit): Map<String, Any?> = error("Not supported in object container")

    open fun select(vararg rows: String, filter: Filter.() -> Unit): Map<String, Any?> = error("Not supported in object container")

    open fun selectAll(filter: Filter.() -> Unit): List<Map<String, Any?>> = error("Not supported in object container")

    open fun selectAll(vararg rows: String, filter: Filter.() -> Unit): List<Map<String, Any?>> = error("Not supported in object container")

    /** 仅限标准 Map 容器 */
    open fun update(map: Map<String, Any?>, filter: Filter.() -> Unit): Unit = error("Not supported in object container")

    /** 仅限标准 Map 容器 */
    open fun insert(map: Map<String, Any?>): Unit = error("Not supported in object container")

    // ==================== 对象 ORM 容器内联便捷接口 ====================

    inline fun <reified T> getOne(noinline filter: Filter.() -> Unit = {}): T? {
        return getOne(T::class.java, filter)
    }

    inline fun <reified T> get(noinline filter: Filter.() -> Unit = {}): List<T> {
        return get(T::class.java, filter)
    }

    inline fun <reified T> findOne(id: Any, noinline filter: Filter.() -> Unit = {}): T? {
        return findOne(T::class.java, id, filter)
    }

    inline fun <reified T> find(id: Any, noinline filter: Filter.() -> Unit = {}): List<T> {
        return find(T::class.java, id, filter)
    }

    inline fun <reified T> sort(row: String, limit: Int = 10, noinline filter: Filter.() -> Unit = {}): List<T> {
        return sort(T::class.java, row, limit, filter)
    }

    inline fun <reified T> sortDescending(row: String, limit: Int = 10, noinline filter: Filter.() -> Unit = {}): List<T> {
        return sortDescending(T::class.java, row, limit, filter)
    }

    inline fun <reified T> getPage(page: Int, size: Int, noinline filter: Filter.() -> Unit = {}): List<T> {
        return getPage(T::class.java, page, size, filter)
    }

    inline fun <reified T> sortPage(row: String, page: Int, size: Int, noinline filter: Filter.() -> Unit = {}): List<T> {
        return sortPage(T::class.java, row, page, size, filter)
    }

    inline fun <reified T> sortDescendingPage(row: String, page: Int, size: Int, noinline filter: Filter.() -> Unit = {}): List<T> {
        return sortDescendingPage(T::class.java, row, page, size, filter)
    }

    inline fun <reified T> selectCursor(noinline filter: Filter.() -> Unit = {}): Cursor<T> {
        return selectCursor(T::class.java, filter)
    }

    inline fun <reified T> sortCursor(row: String, noinline filter: Filter.() -> Unit = {}): Cursor<T> {
        return sortCursor(T::class.java, row, filter)
    }

    inline fun <reified T> sortDescendingCursor(row: String, noinline filter: Filter.() -> Unit = {}): Cursor<T> {
        return sortDescendingCursor(T::class.java, row, filter)
    }

    inline fun <reified T> has(id: Any, noinline filter: Filter.() -> Unit = {}): Boolean {
        return has(T::class.java, id, filter)
    }

    inline fun <reified T> delete(id: Any, noinline filter: Filter.() -> Unit = {}) {
        return delete(T::class.java, id, filter)
    }

    inline fun <reified T> findByKey(data: Any, usePrimaryKey: Boolean = true): List<T> {
        return findByKey(T::class.java, data, usePrimaryKey)
    }

    inline fun <reified T> findOneByKey(data: Any, usePrimaryKey: Boolean = true): T? {
        return findOneByKey(T::class.java, data, usePrimaryKey)
    }

    inline fun <reified T> hasByKey(data: Any, usePrimaryKey: Boolean = true): Boolean {
        return hasByKey(T::class.java, data, usePrimaryKey)
    }

    inline fun <reified T> findByRowId(rowId: Long): T? {
        return findByRowId(T::class.java, rowId)
    }

    inline fun <reified T> findByIds(ids: List<Any>): List<T> {
        return findByIds(T::class.java, ids)
    }

    inline fun <reified T> deleteByIds(ids: List<Any>) {
        return deleteByIds(T::class.java, ids)
    }

    // ==================== 对象 ORM 容器核心接口 ====================

    open fun <T> getOne(type: Class<T>, filter: Filter.() -> Unit = {}): T? = error("Not supported in legacy map/flatten container")

    open fun <T> get(type: Class<T>, filter: Filter.() -> Unit = {}): List<T> = error("Not supported in legacy map/flatten container")

    open fun <T> findOne(type: Class<T>, id: Any, filter: Filter.() -> Unit = {}): T? = error("Not supported in legacy map/flatten container")

    open fun <T> find(type: Class<T>, id: Any, filter: Filter.() -> Unit = {}): List<T> = error("Not supported in legacy map/flatten container")

    open fun <T> sort(type: Class<T>, row: String, limit: Int = 10, filter: Filter.() -> Unit = {}): List<T> = error("Not supported in legacy map/flatten container")

    open fun <T> sortDescending(type: Class<T>, row: String, limit: Int = 10, filter: Filter.() -> Unit = {}): List<T> = error("Not supported in legacy map/flatten container")

    open fun <T> getPage(type: Class<T>, page: Int, size: Int, filter: Filter.() -> Unit = {}): List<T> = error("Not supported in legacy map/flatten container")

    open fun <T> sortPage(type: Class<T>, row: String, page: Int, size: Int, filter: Filter.() -> Unit = {}): List<T> = error("Not supported in legacy map/flatten container")

    open fun <T> sortDescendingPage(type: Class<T>, row: String, page: Int, size: Int, filter: Filter.() -> Unit = {}): List<T> = error("Not supported in legacy map/flatten container")

    open fun <T> selectCursor(type: Class<T>, filter: Filter.() -> Unit = {}): Cursor<T> = error("Not supported in legacy map/flatten container")

    open fun <T> sortCursor(type: Class<T>, row: String, filter: Filter.() -> Unit = {}): Cursor<T> = error("Not supported in legacy map/flatten container")

    open fun <T> sortDescendingCursor(type: Class<T>, row: String, filter: Filter.() -> Unit = {}): Cursor<T> = error("Not supported in legacy map/flatten container")

    open fun update(data: Any, usePrimaryKey: Boolean = true, filter: Filter.() -> Unit = {}): Unit = error("Not supported in legacy map/flatten container")

    open fun updateByKey(data: Any, usePrimaryKey: Boolean = true): Unit = error("Not supported in legacy map/flatten container")

    open fun upsert(dataList: List<Any>): Unit = error("Not supported in legacy map/flatten container")

    open fun insert(dataList: List<Any>): Unit = error("Not supported in legacy map/flatten container")

    open fun insertAndGetKeys(dataList: List<Any>): List<Long> = error("Not supported in legacy map/flatten container")

    open fun <T> findByIds(type: Class<T>, ids: List<Any>): List<T> = error("Not supported in legacy map/flatten container")

    open fun <T> deleteByIds(type: Class<T>, ids: List<Any>): Unit = error("Not supported in legacy map/flatten container")

    open fun updateBatch(dataList: List<Any>): Unit = error("Not supported in legacy map/flatten container")

    open fun <T> has(type: Class<T>, id: Any, filter: Filter.() -> Unit = {}): Boolean = error("Not supported in legacy map/flatten container")

    open fun has(filter: Filter.() -> Unit): Boolean = error("Not supported in legacy map/flatten container")

    open fun <T> delete(type: Class<T>, id: Any, filter: Filter.() -> Unit = {}): Unit = error("Not supported in legacy map/flatten container")

    open fun deleteWhere(filter: Filter.() -> Unit): Unit = error("Not supported in legacy map/flatten container")

    open fun count(filter: Filter.() -> Unit = {}): Long = error("Not supported in legacy map/flatten container")

    open fun <T> findByKey(type: Class<T>, data: Any, usePrimaryKey: Boolean = true): List<T> = error("Not supported in legacy map/flatten container")

    open fun <T> findOneByKey(type: Class<T>, data: Any, usePrimaryKey: Boolean = true): T? = error("Not supported in legacy map/flatten container")

    open fun <T> hasByKey(type: Class<T>, data: Any, usePrimaryKey: Boolean = true): Boolean = error("Not supported in legacy map/flatten container")

    open fun deleteByKey(data: Any, usePrimaryKey: Boolean = true): Unit = error("Not supported in legacy map/flatten container")

    open fun <T> findByRowId(type: Class<T>, rowId: Long): T? = error("Not supported in legacy map/flatten container")

    open fun deleteByRowId(rowId: Long): Unit = error("Not supported in legacy map/flatten container")

    // === 自定义 SQL ===

    open fun <R> select(action: ActionSelect, handler: (ResultSet) -> R): R = error("Not supported in legacy map/flatten container")

    open fun execute(action: Action): Int = error("Not supported in legacy map/flatten container")

    /**
     * 内部函数
     */
    protected fun Any.value(): Any {
        return when (this) {
            is IndexedEnum -> this.index
            is Enum<*> -> this.name
            is UUID -> if (table.host is HostPostgreSQL) this else this.toString()
            is Char -> this.code
            else -> CustomTypeFactory.getCustomType(this)?.serialize(this) ?: this
        }
    }
}

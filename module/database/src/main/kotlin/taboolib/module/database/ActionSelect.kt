package taboolib.module.database

/**
 * TabooLib
 * taboolib.module.database.ActionSelect
 *
 * @author sky
 * @since 2021/6/23 5:07 下午
 */
class ActionSelect(val table: String) : ActionFilterable() {

    /** 去除重复 */
    private var distincts = arrayListOf<String>()

    /** 查询行 */
    private var rows = arrayListOf("*")

    /** 是否显式指定过查询行 */
    private var rowsCustomized = false

    /** 连接 */
    private val join = arrayListOf<Join>()

    /** 分组 */
    private val group = Group(arrayListOf())

    /** 排序 */
    private val order = arrayListOf<Order>()

    /** 求和 */
    private val sum = arrayListOf<Sum>()

    /** 限制 */
    private var limit = -1

    /** 偏移 */
    private var offset = -1

    /** 语句 */
    override val query: String
        get() {
            val projections = ArrayList<String>()
            if (distincts.isEmpty()) {
                if (rowsCustomized || sum.isEmpty()) {
                    rows.forEach { projections += it.asFormattedColumnName() }
                }
                sum.forEach { projections += it.query }
            }
            return Statement("SELECT")
                .addSegmentIfTrue(projections.isNotEmpty()) {
                    addSegment(projections.joinToString(", "))
                }
                .addSegmentIfTrue(distincts.isNotEmpty()) {
                    addSegment("DISTINCT")
                    addKeys(distincts.toTypedArray(), false)
                }
                .addSegment("FROM")
                .addSegment(table.asFormattedColumnName())
                .addSegmentIfTrue(join.isNotEmpty()) {
                    addOperations(join, separator = " ")
                }
                .addFilter(filter)
                .addSegmentIfTrue(group.values.isNotEmpty()) {
                    addSegment(group.query)
                }
                .addSegmentIfTrue(order.isNotEmpty()) {
                    addSegment("ORDER BY")
                    addOperations(order)
                }
                .addSegmentIfTrue(limit > 0) {
                    addSegment("LIMIT $limit")
                        .addSegmentIfTrue(offset > 0) {
                            addSegment("OFFSET $offset")
                        }
                }.build()
        }

    /** 元素 */
    override val elements: List<Any>
        get() {
            val el = ArrayList<Any>()
            el.addAll(join.flatMap { it.elements })
            el.addAll(filter?.elements ?: emptyList())
            return el
        }

    /**
     * 选择并返回表中关于 [row] 的所有数据，与 [distincts] 互斥
     */
    fun rows(vararg row: String) {
        rows.clear()
        rows += row
        rowsCustomized = true
        distincts.clear()
    }

    /**
     * 选择并返回表中关于 [distinct] 的非重复数据，与 [rows] 互斥
     */
    fun distinct(vararg distinct: String) {
        rows.clear()
        rowsCustomized = false
        distincts += distinct
    }

    /**
     * 分组
     */
    fun groupBy(vararg values: Any): Group {
        group.reset()
        group.values.addAll(listOf(*values))
        return group
    }

    /**
     * 排序（老版本写法）
     */
    @Deprecated("use orderBy instead", ReplaceWith("orderBy(row)"))
    fun order(row: String, desc: Boolean = false) {
        this.order += Order(row, if (desc) Order.Type.DESC else Order.Type.ASC)
    }

    /**
     * 排序
     *
     * 在config中可以使用castType来对列进行类型转换
     * 然后使用转换后的row进行排序
     */
    fun orderBy(row: String, type: Order.Type = Order.Type.ASC, config: Order.() -> Unit = {}) {
        this.order += Order(row, type).also(config)
    }

    /**
     * 求和
     *
     * 对某个列的值求和 然后结果转换为另一个临时列
     */
    fun sum(row: String, tempRow: String, config: Sum.() -> Unit = {}) {
        this.sum += Sum(row, tempRow).also(config)
    }

    /**
     * 数量限制
     */
    fun limit(limit: Int) {
        this.limit = limit
    }

    /**
     * 偏移量
     */
    fun offset(offset: Int) {
        this.offset = offset
    }

    /**
     * 内连接（两表的交集）
     */
    fun innerJoin(table: String, func: JoinFilter.() -> Unit) {
        join += Join(JoinType.INNER, table, JoinFilter().also(func))
    }

    /**
     * 内连接（带子查询参数）
     */
    fun innerJoin(table: String, params: List<Any>, func: JoinFilter.() -> Unit) {
        join += Join(JoinType.INNER, table, JoinFilter().also(func), params)
    }

    /**
     * 左连接（左表的每一行都会加上右表中符合条件的行）
     */
    fun leftJoin(table: String, func: JoinFilter.() -> Unit) {
        join += Join(JoinType.LEFT, table, JoinFilter().also(func))
    }

    /**
     * 左连接（带子查询参数）
     */
    fun leftJoin(table: String, params: List<Any>, func: JoinFilter.() -> Unit) {
        join += Join(JoinType.LEFT, table, JoinFilter().also(func), params)
    }

    /**
     * 右连接（右表的每一行都会加上左表中符合条件的行）
     */
    fun rightJoin(table: String, func: JoinFilter.() -> Unit) {
        join += Join(JoinType.RIGHT, table, JoinFilter().also(func))
    }

    /**
     * 右连接（带子查询参数）
     */
    fun rightJoin(table: String, params: List<Any>, func: JoinFilter.() -> Unit) {
        join += Join(JoinType.RIGHT, table, JoinFilter().also(func), params)
    }
}

package com.probe.bukkit.module

import taboolib.common.platform.function.getDataFolder
import taboolib.expansion.Id
import taboolib.expansion.Key
import taboolib.expansion.Length
import taboolib.expansion.ioc.annotation.Component
import taboolib.expansion.ioc.annotation.PostConstruct
import taboolib.expansion.ioc.annotation.Resource
import taboolib.expansion.ioc.bean.BeanContainer
import taboolib.expansion.persistentContainer
import taboolib.module.database.ColumnOptionSQLite
import taboolib.module.database.ColumnTypeSQLite
import taboolib.module.database.Database
import taboolib.module.database.HostSQLite
import taboolib.module.database.Table
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertFalse
import taboolib.verification.probe.LiveAssert.assertNotNull
import taboolib.verification.probe.LiveAssert.assertNull
import taboolib.verification.probe.LiveAssert.assertSame
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite
import java.io.File

@Component
class ProbeIocRepo {
    var ready = false

    @PostConstruct
    fun onInit() {
        ready = true
    }
}

@Component
class ProbeIocService {
    @Resource
    lateinit var repo: ProbeIocRepo
    var wiredAtInit = false

    @PostConstruct
    fun onInit() {
        wiredAtInit = repo.ready
    }
}

data class ProbeAccount(
    @Id
    @Length(64)
    val uuid: String,
    @Key
    @Length(32)
    val server: String,
    var balance: Int,
    var active: Boolean,
)

@LiveTestSuite("module.database.sqlite_ptc", order = 135)
object DatabaseAndPtcLiveSuite : LiveSuite {

    @LiveCase("module:database HostSQLite Table DSL executes CRUD, enforces WAL pragma, and rolls back failed transactions")
    fun sqlTableCrudAndTransactionRollback() {
        val dbFile = File(getDataFolder(), "probe-sql-dsl.db")
        if (dbFile.exists()) dbFile.delete()
        val host = HostSQLite(dbFile)
        val ds = Database.createDataSourceWithoutConfig(host)
        try {
            // 验证 WAL 模式与 busy_timeout 参数在真实 SQLite JDBC 上生效
            ds.connection.use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("PRAGMA journal_mode").use { rs ->
                        assertTrue(rs.next())
                        assertEquals("wal", rs.getString(1).lowercase())
                    }
                }
            }

            val table = Table("probe_kv", host) {
                add("k") {
                    type(ColumnTypeSQLite.TEXT, 64) {
                        options(ColumnOptionSQLite.PRIMARY_KEY)
                    }
                }
                add("v") {
                    type(ColumnTypeSQLite.INTEGER)
                }
            }
            table.createTable(ds)

            table.insert(ds, "k", "v") { value("alpha", 10) }
            table.insert(ds, "k", "v") { value("beta", 25) }

            val initial = table.select(ds) {
                where { "k" eq "alpha" }
            }.firstOrNull { getInt("v") }
            assertEquals(10, initial)

            table.update(ds) {
                set("v", 99)
                where { "k" eq "alpha" }
            }
            val updated = table.select(ds) {
                where { "k" eq "alpha" }
            }.firstOrNull { getInt("v") }
            assertEquals(99, updated)

            // 事务中第二条 SQL 违反主键唯一约束时，整个事务必须回滚，不能留下第一条插入的脏数据
            val txResult = table.transaction(ds) {
                insert("k", "v") { value("rolled_back", 777) }
                insert("k", "v") { value("alpha", 888) } // duplicate PRIMARY KEY -> SQLException
            }
            assertTrue(txResult.isFailure, "Transaction violating PRIMARY KEY constraint must return failure Result")
            assertFalse(
                table.find(ds) { where { "k" eq "rolled_back" } },
                "Rolled-back row must not be persisted in SQLite",
            )

            table.delete(ds) { where { "k" eq "beta" } }
            assertFalse(table.find(ds) { where { "k" eq "beta" } })
        } finally {
            (ds as? AutoCloseable)?.close()
        }
    }

    @LiveCase("database-ptc-object PersistentContainer + DataMapper executes entity CRUD, pagination, and transaction rollback on real SQLite")
    fun ptcObjectEntityCrudAndRollback() {
        val dbFile = File(getDataFolder(), "probe-ptc-object.db")
        if (dbFile.exists()) dbFile.delete()
        val container = persistentContainer(dbFile) {
            new<ProbeAccount>()
        }
        try {
            val mapper = container.mapper<ProbeAccount>()
            mapper.insert(ProbeAccount("u-1", "survival", 500, true))
            mapper.insert(ProbeAccount("u-2", "survival", 1200, true))
            mapper.insert(ProbeAccount("u-3", "lobby", 50, false))

            val loaded = assertNotNull(mapper.findById("u-2"))
            assertEquals(1200, loaded.balance)
            assertEquals("survival", loaded.server)
            assertTrue(loaded.active)

            loaded.balance = 1500
            mapper.updateByKey(loaded)
            assertEquals(1500, mapper.findById("u-2")?.balance)

            val page = mapper.sortDescendingPage("balance", page = 1, size = 2)
            assertEquals(3L, page.total)
            assertEquals(listOf("u-2", "u-1"), page.content.map { it.uuid })

            // DataMapper 事务回滚验证
            val rollback = mapper.transaction {
                insert(ProbeAccount("u-ghost", "survival", 9999, true))
                error("abort ptc tx")
            }
            assertTrue(rollback.isFailure, "Failed PTC transaction must return failure")
            assertNull(mapper.findById("u-ghost"), "Rolled-back PTC entity must not exist")

            mapper.deleteById("u-3")
            assertNull(mapper.findById("u-3"))
            assertEquals(2L, mapper.count())
        } finally {
            container.close()
        }
    }

    @LiveCase("database-ioc ComponentVisitor auto-discovers @Component beans, injects @Resource in topological order, and runs @PostConstruct")
    fun iocAutoDiscoveryAndWiringOnLiveServer() {
        assertTrue(BeanContainer.initialized, "ComponentLifecycle must initialize BeanContainer during ACTIVE")
        val repo = assertNotNull(BeanContainer.getBean(ProbeIocRepo::class.java), "ProbeIocRepo must be registered")
        val svc = assertNotNull(BeanContainer.getBean(ProbeIocService::class.java), "ProbeIocService must be registered")
        assertSame(repo, svc.repo, "@Resource must inject singleton ProbeIocRepo")
        assertTrue(repo.ready && svc.wiredAtInit, "Topological @PostConstruct must initialize repo before service")
    }
}

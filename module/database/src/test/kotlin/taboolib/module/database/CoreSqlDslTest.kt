package taboolib.module.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger

class CoreSqlDslTest {

    @TempDir
    lateinit var tempDir: Path

    private fun newDataSource(fileName: String, maxPoolSize: Int = 4): Pair<HostSQLite, HikariDataSource> {
        val host = HostSQLite(tempDir.resolve(fileName).toFile())
        val config = HikariConfig().apply {
            jdbcUrl = "${host.connectionUrl}?journal_mode=WAL&busy_timeout=5000&synchronous=NORMAL"
            driverClassName = host.driverClass
            maximumPoolSize = maxPoolSize
            minimumIdle = 1
        }
        return host to HikariDataSource(config)
    }

    private fun newPluginContext(id: String): PluginContext {
        val folder = tempDir.resolve("plugins/$id").toFile().apply { mkdirs() }
        val cl = URLClassLoader(emptyArray<URL>(), javaClass.classLoader)
        return PluginContext(id, "1.0.0", folder, File(folder, "$id.jar"), cl, Any())
    }

    @Test
    fun `table ddl create table alter column and indexes`() {
        val (host, ds) = newDataSource("ddl.db")
        ds.use { dataSource ->
            val table = Table("players", host) {
                add { id() }
                add("name") {
                    type(ColumnTypeSQLite.TEXT) {
                        options(ColumnOptionSQLite.NOTNULL, ColumnOptionSQLite.UNIQUE)
                    }
                }
                add("score") {
                    type(ColumnTypeSQLite.INTEGER) {
                        def = 0
                    }
                }
                index("idx_players_score", listOf("score"))
            }

            table.createTable(dataSource, checkExists = true)
            // Idempotent re-creation
            table.createTable(dataSource, checkExists = true)
            // Explicit additional index creation
            table.createIndex(dataSource, "idx_players_name_score", listOf("name", "score"), unique = true, checkExists = true)
            table.createIndex(dataSource, "idx_players_name_score", listOf("name", "score"), unique = true, checkExists = true)

            // Add column via ALTER TABLE
            table.workspace(dataSource) {
                executeUpdate("ALTER TABLE `players` ADD COLUMN `guild` TEXT DEFAULT 'none'")
            }.run()

            table.insert(dataSource, "name") {
                value("Alice")
            }

            val row = table.select(dataSource) {
                where("name" eq "Alice")
            }.first {
                Triple(getString("name"), getInt("score"), getString("guild"))
            }
            assertEquals(Triple("Alice", 0, "none"), row)

            // Verify indexes exist in SQLite sqlite_master
            val indexes = table.workspace(dataSource) {
                executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'players'")
            }.map { getString("name") }
            assertTrue(indexes.contains("idx_players_score"))
            assertTrue(indexes.contains("idx_players_name_score"))
        }
    }

    @Test
    fun `crud insert select filters ordering pagination distinct group sum and join`() {
        val (host, ds) = newDataSource("dsl.db")
        ds.use { dataSource ->
            val items = Table("items", host) {
                add { id() }
                add("category") { type(ColumnTypeSQLite.TEXT) }
                add("name") { type(ColumnTypeSQLite.TEXT) }
                add("price") { type(ColumnTypeSQLite.INTEGER) }
                add("tag") { type(ColumnTypeSQLite.TEXT) }
            }
            val categories = Table("categories", host) {
                add("code") {
                    type(ColumnTypeSQLite.TEXT) {
                        options(ColumnOptionSQLite.PRIMARY_KEY)
                    }
                }
                add("label") { type(ColumnTypeSQLite.TEXT) }
            }
            items.createTable(dataSource)
            categories.createTable(dataSource)

            categories.insert(dataSource, "code", "label") {
                value("weapon", "Weapons")
                value("armor", "Armor")
                value("potion", "Potions")
            }

            var generatedId = -1L
            items.insert(dataSource, "category", "name", "price", "tag") {
                value("weapon", "Iron Sword", 100, "common")
                value("weapon", "Diamond Sword", 500, "rare")
                value("armor", "Iron Chestplate", 250, "common")
                value("armor", "Netherite Helm", 700, "epic")
                value("potion", "Healing", 50, null)
                onFinally { _ ->
                    generatedKeys.use { rs ->
                        if (rs.next()) generatedId = rs.getLong(1)
                    }
                }
            }
            assertTrue(generatedId > 0)

            // find / first / firstOrNull
            assertTrue(items.find(dataSource) { where("name" eq "Iron Sword") })
            assertFalse(items.find(dataSource) { where("name" eq "Missing") })
            assertNull(items.select(dataSource) { where("name" eq "Missing") }.firstOrNull { getString("name") })
            assertEquals(
                "Healing",
                items.select(dataSource) { where("tag" eq null) }.first { getString("name") }
            )

            // where: and / or / between / inside / like / gt / lte / not
            val filtered = items.select(dataSource) {
                where {
                    (("category" eq "weapon") or ("category" eq "armor")) and ("price" between (100 to 500))
                }
                orderBy("price", Order.Type.DESC)
            }.map { getString("name") }
            assertEquals(listOf("Diamond Sword", "Iron Chestplate", "Iron Sword"), filtered)

            val blockAndOr = items.select(dataSource) {
                where {
                    or {
                        and {
                            "category" eq "weapon"
                            "price" gte 500
                        }
                        "name" like "%Heal%"
                    }
                }
                orderBy("price", Order.Type.ASC)
            }.map { getString("name") }
            assertEquals(listOf("Healing", "Diamond Sword"), blockAndOr)

            val insideResult = items.select(dataSource) {
                where("name" inside arrayOf("Iron Sword", "Healing"))
                orderBy("name", Order.Type.ASC)
            }.map { getString("name") }
            assertEquals(listOf("Healing", "Iron Sword"), insideResult)

            // Regression: not(...) inside where { ... } must negate rather than keep original criteria
            val notWeapon = items.select(dataSource) {
                where {
                    not("category" eq "weapon")
                }
                orderBy("price", Order.Type.ASC)
            }.map { getString("name") }
            assertEquals(listOf("Healing", "Iron Chestplate", "Netherite Helm"), notWeapon)

            val notCombined = items.select(dataSource) {
                where {
                    not("category" eq "potion") and ("price" lt 300)
                }
                orderBy("price", Order.Type.ASC)
            }.map { getString("name") }
            assertEquals(listOf("Iron Sword", "Iron Chestplate"), notCombined)

            // limit & offset + rows
            val paged = items.select(dataSource) {
                rows("name", "price")
                orderBy("price", Order.Type.ASC)
                limit(2)
                offset(1)
            }.map { getString("name") to getInt("price") }
            assertEquals(listOf("Iron Sword" to 100, "Iron Chestplate" to 250), paged)

            // distinct
            val distinctCategories = items.select(dataSource) {
                distinct("category")
                orderBy("category", Order.Type.ASC)
            }.map { getString("category") }
            assertEquals(listOf("armor", "potion", "weapon"), distinctCategories)

            // Regression: sum() standalone and rows() + sum() + groupBy()
            val totalSum = items.select(dataSource) {
                sum("price", "total_price")
            }.first { getInt("total_price") }
            assertEquals(1600, totalSum)

            val groupedTotals = items.select(dataSource) {
                rows("category")
                sum("price", "total_price")
                groupBy("category")
                orderBy("category", Order.Type.ASC)
            }.map { getString("category") to getInt("total_price") }
            assertEquals(listOf("armor" to 950, "potion" to 50, "weapon" to 600), groupedTotals)

            // innerJoin with pre(...)
            val joined = items.select(dataSource) {
                rows("items.name", "categories.label")
                innerJoin("categories") {
                    on("items.category" eq pre("categories.code"))
                }
                where("items.price" gt 400)
                orderBy("items.price", Order.Type.ASC)
            }.map { getString("name") to getString("label") }
            assertEquals(listOf("Diamond Sword" to "Weapons", "Netherite Helm" to "Armor"), joined)

            // update (value, null, pre expression)
            val updated = items.update(dataSource) {
                set("price", pre("(`price` + 25)"))
                set("tag", "upgraded")
                where("name" eq "Iron Sword")
            }
            assertEquals(1, updated)
            assertEquals(
                125 to "upgraded",
                items.select(dataSource) { where("name" eq "Iron Sword") }.first { getInt("price") to getString("tag") }
            )

            items.update(dataSource) {
                set("tag", null)
                where("name" eq "Iron Sword")
            }
            assertNull(items.select(dataSource) { where("name" eq "Iron Sword") }.first { getString("tag") })

            // delete
            val deleted = items.delete(dataSource) {
                where("category" eq "potion")
            }
            assertEquals(1, deleted)
            assertFalse(items.find(dataSource) { where("category" eq "potion") })
        }
    }

    @Test
    fun `workspace batch execution eager update deduplication and connection release`() {
        val (host, ds) = newDataSource("workspace.db", maxPoolSize = 1)
        ds.use { dataSource ->
            val table = Table("logs", host) {
                add { id() }
                add("msg") { type(ColumnTypeSQLite.TEXT) }
            }
            table.createTable(dataSource)

            // Regression: calling .run() on insert inside workspace and then .run() on workspace must NOT insert twice
            var selectedCount = -1
            table.workspace(dataSource) {
                insert("msg") { value("first") }.run()
                insert("msg") { value("second") }.run()
                selectedCount = select { }.map { getString("msg") }.size
            }.run()
            assertEquals(2, selectedCount)

            val allMsgs = table.select(dataSource) {
                orderBy("id", Order.Type.ASC)
            }.map { getString("msg") }
            assertEquals(listOf("first", "second"), allMsgs)

            // Exception inside workspace block closes connection cleanly
            assertThrows(IllegalStateException::class.java) {
                table.workspace(dataSource) {
                    insert("msg") { value("before-boom") }.run()
                    throw IllegalStateException("workspace failure")
                }
            }
            assertEquals(0, dataSource.hikariPoolMXBean.activeConnections)

            // Empty workspace that touched connection still closes it cleanly
            assertThrows(IllegalStateException::class.java) {
                table.workspace(dataSource) {
                    // touch lazy connection without registering any processor
                    assertFalse(connection.isClosed)
                }
            }
            assertEquals(0, dataSource.hikariPoolMXBean.activeConnections)

            // Pool of size 1 remains usable after errors
            assertTrue(table.find(dataSource) { where("msg" eq "before-boom") })
            assertEquals(0, dataSource.hikariPoolMXBean.activeConnections)
        }
    }

    @Test
    fun `transaction commit rollback on sql error and runtime exception without leaking connections`() {
        val (host, ds) = newDataSource("tx.db", maxPoolSize = 1)
        ds.use { dataSource ->
            val accounts = Table("accounts", host) {
                add("owner") {
                    type(ColumnTypeSQLite.TEXT) {
                        options(ColumnOptionSQLite.PRIMARY_KEY)
                    }
                }
                add("balance") {
                    type(ColumnTypeSQLite.INTEGER) {
                        options(ColumnOptionSQLite.NOTNULL)
                    }
                }
            }
            accounts.createTable(dataSource)

            // 1. Successful transaction commits all operations
            val commitResult = accounts.transaction(dataSource) {
                insert("owner", "balance") { value("alice", 100) }
                insert("owner", "balance") { value("bob", 200) }
                update {
                    set("balance", 150)
                    where("owner" eq "alice")
                }
            }
            assertTrue(commitResult.isSuccess)
            assertEquals(150, accounts.select(dataSource) { where("owner" eq "alice") }.first { getInt("balance") })
            assertEquals(200, accounts.select(dataSource) { where("owner" eq "bob") }.first { getInt("balance") })
            assertEquals(0, dataSource.hikariPoolMXBean.activeConnections)

            // 2. SQLException (PK violation) rolls back entire transaction and returns Result.failure
            val sqlFailure = accounts.transaction(dataSource) {
                update {
                    set("balance", 999)
                    where("owner" eq "alice")
                }
                // duplicate primary key triggers SQLException
                insert("owner", "balance") { value("bob", 500) }
            }
            assertTrue(sqlFailure.isFailure)
            assertTrue(sqlFailure.exceptionOrNull() is SQLException)
            assertEquals(150, accounts.select(dataSource) { where("owner" eq "alice") }.first { getInt("balance") })
            assertEquals(0, dataSource.hikariPoolMXBean.activeConnections)

            // 3. RuntimeException thrown inside transaction block rolls back eagerly run writes and returns connection
            assertThrows(IllegalArgumentException::class.java) {
                accounts.transaction(dataSource) {
                    update {
                        set("balance", 777)
                        where("owner" eq "alice")
                    }.run()
                    throw IllegalArgumentException("abort mid-tx")
                }
            }
            assertEquals(150, accounts.select(dataSource) { where("owner" eq "alice") }.first { getInt("balance") })
            assertEquals(0, dataSource.hikariPoolMXBean.activeConnections)

            // 4. Pool of size 1 stays healthy across repeated transactions & autoCommit is restored
            repeat(5) { idx ->
                val res = accounts.transaction(dataSource) {
                    update {
                        set("balance", 150 + idx + 1)
                        where("owner" eq "alice")
                    }
                }
                assertTrue(res.isSuccess)
            }
            assertEquals(155, accounts.select(dataSource) { where("owner" eq "alice") }.first { getInt("balance") })
            dataSource.connection.use { conn ->
                assertTrue(conn.autoCommit)
            }
        }
    }

    @Test
    fun `host sqlite multi plugin context isolation and close releases only owning plugin datasource`() {
        val ctxA = newPluginContext("plugin-alpha")
        val ctxB = newPluginContext("plugin-beta")
        val closeCountA = AtomicInteger(0)
        val closeCountB = AtomicInteger(0)

        try {
            val hostA = HostSQLite(File(ctxA.dataFolder, "alpha.db"))
            val hostB = HostSQLite(File(ctxB.dataFolder, "beta.db"))

            val dsA = ScopedContext.callWith(ctxA) {
                Database.prepareClose { closeCountA.incrementAndGet() }
                hostA.createDataSource(autoRelease = true, withoutConfig = true) as HikariDataSource
            }
            val dsB = ScopedContext.callWith(ctxB) {
                Database.prepareClose { closeCountB.incrementAndGet() }
                hostB.createDataSource(autoRelease = true, withoutConfig = true) as HikariDataSource
            }

            val tableA = Table("kv", hostA) {
                add("k") { type(ColumnTypeSQLite.TEXT) { options(ColumnOptionSQLite.PRIMARY_KEY) } }
                add("v") { type(ColumnTypeSQLite.TEXT) }
            }
            val tableB = Table("kv", hostB) {
                add("k") { type(ColumnTypeSQLite.TEXT) { options(ColumnOptionSQLite.PRIMARY_KEY) } }
                add("v") { type(ColumnTypeSQLite.TEXT) }
            }
            tableA.createTable(dsA)
            tableB.createTable(dsB)

            tableA.insert(dsA, "k", "v") { value("shared_key", "from-alpha") }
            tableB.insert(dsB, "k", "v") { value("shared_key", "from-beta") }

            assertEquals("from-alpha", tableA.select(dsA) { where("k" eq "shared_key") }.first { getString("v") })
            assertEquals("from-beta", tableB.select(dsB) { where("k" eq "shared_key") }.first { getString("v") })

            // Unload plugin A: closes dsA and runs close callback A, without touching plugin B
            ctxA.close()
            assertEquals(1, closeCountA.get())
            assertTrue(dsA.isClosed)
            assertEquals(0, closeCountB.get())
            assertFalse(dsB.isClosed)

            // Plugin B still operates normally
            tableB.update(dsB) {
                set("v", "from-beta-updated")
                where("k" eq "shared_key")
            }
            assertEquals("from-beta-updated", tableB.select(dsB) { where("k" eq "shared_key") }.first { getString("v") })

            // Creating a DataSource on an already-closed context fails fast
            assertThrows(IllegalStateException::class.java) {
                ScopedContext.callWith(ctxA) {
                    hostA.createDataSource(autoRelease = true, withoutConfig = true)
                }
            }

            // Unload plugin B
            ctxB.close()
            assertEquals(1, closeCountB.get())
            assertTrue(dsB.isClosed)
        } finally {
            runCatching { ctxA.close() }
            runCatching { ctxB.close() }
        }
    }
}

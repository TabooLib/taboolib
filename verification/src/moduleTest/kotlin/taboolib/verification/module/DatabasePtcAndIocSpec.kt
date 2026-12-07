package taboolib.verification.module

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.expansion.ioc.annotation.Component
import taboolib.expansion.ioc.annotation.PostConstruct
import taboolib.expansion.ioc.annotation.PreDestroy
import taboolib.expansion.ioc.annotation.Resource
import taboolib.expansion.ioc.bean.BeanContainer
import taboolib.expansion.ioc.bean.BeanScope
import taboolib.expansion.persistentContainer
import taboolib.module.database.HostH2
import taboolib.verification.common.CommonSandbox
import taboolib.verification.common.WithCommonSandbox
import java.io.File
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 合并覆盖 `database-ptc`（标准容器/服务器容器/扁平容器 SQLite 真实读写与全 null 防护）、
 * `database-h2`（HostH2 配置）与 `database-ioc`（拓扑排序、循环依赖二阶段注入、作用域与多插件上下文隔离）。
 */
@WithCommonSandbox
class DatabasePtcAndIocSpec {

    @TempDir
    lateinit var tempDir: Path

    companion object {
        val lifecycleEvents = CopyOnWriteArrayList<String>()
    }

    @Component
    class RepoBean {
        var ready = false

        @PostConstruct
        fun init() {
            ready = true
            lifecycleEvents += "init:RepoBean"
        }

        @PreDestroy
        fun destroy() {
            lifecycleEvents += "destroy:RepoBean"
        }
    }

    @Component
    class ServiceBean {
        @Resource
        lateinit var repo: RepoBean

        @PostConstruct
        fun init() {
            assertTrue(repo.ready, "Dependency RepoBean must be initialized before ServiceBean @PostConstruct")
            lifecycleEvents += "init:ServiceBean"
        }

        @PreDestroy
        fun destroy() {
            lifecycleEvents += "destroy:ServiceBean"
        }
    }

    @Component
    class CycleA {
        @Resource
        lateinit var b: CycleB
    }

    @Component
    class CycleB {
        @Resource
        lateinit var a: CycleA
    }

    @Component(scope = BeanScope.PROTOTYPE)
    class PrototypeTask {
        @Resource
        lateinit var repo: RepoBean
        var constructed = false

        @PostConstruct
        fun init() {
            constructed = true
        }
    }

    @Test
    fun `database-ptc runs real SQLite standard, server, and flatten containers and persists null values accurately`() {
        val dbFile = tempDir.resolve("ptc-test.db").toFile()
        val container = persistentContainer(dbFile) {
            container("player_stats") {
                data("coins", int = true)
                data("title", length = 64)
            }
            container("server_kv", server = true) {
                data("k", length = 64)
                data("v", length = 128)
            }
            flatContainer("player_meta")
        }
        try {
            val uid = UUID.randomUUID()
            val stats = container["player_stats"]
            stats[uid] = mapOf("coins" to 100, "title" to null)
            assertEquals(100, (stats[uid]["coins"] as Number).toInt())
            assertNull(stats[uid]["title"], "Normal container insert must preserve explicit null column")
            // 更新已存在行 + 局部列读取
            stats[uid] = mapOf("coins" to 250, "title" to "Novice")
            assertEquals(mapOf("coins" to 250), stats[uid, "coins"].mapValues { (it.value as Number).toInt() })
            assertEquals("Novice", stats[uid]["title"])

            // 非玩家服务器容器：insert/update 允许写入 null 列，空 map 安全跳过
            val kv = container["server_kv"]
            kv.insert(mapOf("k" to "motd", "v" to "hello"))
            assertEquals("hello", kv.select("v") { "k" eq "motd" }["v"])
            kv.update(mapOf("v" to "updated")) { "k" eq "motd" }
            assertEquals("updated", kv.select("v") { "k" eq "motd" }["v"])
            kv.insert(mapOf("k" to "nullable_row", "v" to null))
            val nullableRow = kv.select("k", "v") { "k" eq "nullable_row" }
            assertEquals("nullable_row", nullableRow["k"])
            assertNull(nullableRow["v"], "Server container insert must allow null value")
            kv.update(mapOf("k" to "upsert_null", "v" to null)) { "k" eq "upsert_null" }
            assertEquals("upsert_null", kv.select("k", "v") { "k" eq "upsert_null" }["k"])
            assertNull(kv.select("k", "v") { "k" eq "upsert_null" }["v"])
            kv.insert(emptyMap())
            kv.update(emptyMap()) { "k" eq "motd" }

            // 扁平容器：批量插入 + 混合更新插入 + 允许插入 null 值
            val meta = container["player_meta"]
            meta[uid] = mapOf("theme" to "dark", "lang" to "zh_CN")
            assertEquals(setOf("theme", "lang"), meta.keys(uid).toSet())
            assertEquals("dark", meta[uid]["theme"])
            meta[uid] = mapOf("theme" to "light", "rank" to "vip", "nullable_key" to null)
            assertEquals("light", meta[uid]["theme"])
            assertEquals("vip", meta[uid]["rank"])
            assertTrue("nullable_key" in meta.keys(uid), "Flatten container insert must allow null value")
            assertNull(meta[uid]["nullable_key"])
            meta[uid] = mapOf("only_null_key" to null)
            assertTrue("only_null_key" in meta.keys(uid))
            assertNull(meta[uid]["only_null_key"])
        } finally {
            container.close()
        }
    }

    @Test
    fun `database-h2 HostH2 builds MySQL-compatible JDBC URL and driver contract`() {
        val h2File = File(tempDir.toFile(), "sample")
        val host = HostH2(h2File)
        assertEquals("org.h2.Driver", host.driverClass)
        assertTrue(host.connectionUrl.startsWith("jdbc:h2:") && host.connectionUrl.endsWith(";MODE=MySQL"))
        assertEquals(host.connectionUrl, host.connectionUrlSimple)
    }

    @Test
    fun `database-ioc resolves topological order, handles circular dependencies, honors scopes, and isolates PluginContexts`(
        sandbox: CommonSandbox,
    ) {
        lifecycleEvents.clear()
        val pluginA = sandbox.createPlugin("ioc-alpha")
        val pluginB = sandbox.createPlugin("ioc-beta")

        // 在 pluginA 中注册（故意先注册依赖方 ServiceBean 再注册 RepoBean，验证拓扑排序）
        pluginA.scoped {
            BeanContainer.register(ServiceBean::class.java)
            BeanContainer.register(RepoBean::class.java)
            BeanContainer.register(CycleA::class.java)
            BeanContainer.register(CycleB::class.java)
            BeanContainer.register(PrototypeTask::class.java)
            BeanContainer.initialize()

            val repo = BeanContainer.getBean(RepoBean::class.java)
            val svc = BeanContainer.getBean(ServiceBean::class.java)
            assertNotNull(repo)
            assertNotNull(svc)
            assertSame(repo, svc!!.repo)

            // 拓扑顺序：RepoBean 必须先于 ServiceBean 执行 @PostConstruct
            assertEquals(listOf("init:RepoBean", "init:ServiceBean"), lifecycleEvents)

            // 循环依赖二阶段注入
            val ca = BeanContainer.getBean(CycleA::class.java)!!
            val cb = BeanContainer.getBean(CycleB::class.java)!!
            assertSame(cb, ca.b)
            assertSame(ca, cb.a)

            // PROTOTYPE 每次新建实例且完成依赖注入与 @PostConstruct
            val p1 = BeanContainer.getBean(PrototypeTask::class.java)!!
            val p2 = BeanContainer.getBean(PrototypeTask::class.java)!!
            assertNotSame(p1, p2)
            assertSame(repo, p1.repo)
            assertTrue(p1.constructed && p2.constructed)
        }

        // pluginB 的 BeanContainer 必须完全隔离，看不到 pluginA 的任何 Bean
        pluginB.scoped {
            assertNull(BeanContainer.getBean(RepoBean::class.java))
            BeanContainer.register(RepoBean::class.java)
            BeanContainer.initialize()
            assertNotNull(BeanContainer.getBean(RepoBean::class.java))
            assertNull(BeanContainer.getBean(ServiceBean::class.java))
        }

        // 关闭 pluginA 触发 @PreDestroy 且不影响 pluginB
        pluginA.scoped { BeanContainer.shutdown() }
        assertTrue("destroy:RepoBean" in lifecycleEvents && "destroy:ServiceBean" in lifecycleEvents)
        pluginB.scoped {
            assertNotNull(BeanContainer.getBean(RepoBean::class.java), "Shutting down pluginA must not affect pluginB IoC")
            BeanContainer.shutdown()
        }
    }
}

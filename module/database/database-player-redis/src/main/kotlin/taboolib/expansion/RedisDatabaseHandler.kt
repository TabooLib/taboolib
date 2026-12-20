package taboolib.expansion

import taboolib.common.TabooLib
import taboolib.common.io.newFile
import taboolib.common.platform.function.getDataFolder
import taboolib.common.platform.function.pluginId
import taboolib.library.configuration.ConfigurationSection
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 *  创建 Redis 数据管理器
 *  配置文件要求如下:
 *  Database:
 *   enable: false
 *   host: localhost
 *   port: 3306
 *   user: root
 *   password: root
 *   database: minecraft
 *   table: elytra
 * Redis:
 *   enable: false
 *   host: localhost
 *   port: 6379
 *   user: user
 *   password: password
 *   connect: 32
 *   timeout: 1000
 */
class RedisDatabaseHandler(
    val conf: ConfigurationSection,
    var table: String = "",
    flags: List<String> = emptyList(),
    clearFlags: Boolean = false,
    ssl: String? = null,
    dataFile: String = "data.db",
) : Closeable {

    val database: Database
    private var connector: SingleRedisConnector? = null
    var connection: SingleRedisConnection? = null
    private val closed = AtomicBoolean(false)
    private val contextRegistration = AtomicReference<AutoCloseable?>(null)

    /**
     * 玩家Redis数据容器。
     */
    val redisDataContainer = ConcurrentHashMap<String, RedisDataContainer>()

    init {
        val dbSection = conf.getConfigurationSection("Database") ?: error("Missing 'Database' section")
        if (table.isBlank()) {
            table = dbSection.getString("table", pluginId)!!
        }
        database = if (dbSection.getBoolean("enable")) {
            buildPlayerDatabase(dbSection, table, flags, clearFlags, ssl)
        } else {
            buildPlayerDatabase(newFile(getDataFolder(), dataFile), table)
        }
        val redis = conf.getConfigurationSection("Redis") ?: error("Missing 'Redis' section")
        if (redis.getBoolean("enable")) {
            connector = AlkaidRedis.create().fromConfig(redis)
            connection?.close()
            connection = connector!!.connect().connection()
        }
        contextRegistration.getAndSet(TabooLib.activeContextOrNull()?.registerCloseable(this))?.close()
    }

    /**
     *  初始化数据容器
     *  这个user作为索引，不一定非得是玩家的UUID
     */
    fun setupRedisDataContainer(user: String): RedisDataContainer {
        return redisDataContainer.computeIfAbsent(user) { RedisDataContainer(user, database, this) }
    }

    /**
     *  获取数据容器
     */
    fun getRedisDataContainer(user: String): RedisDataContainer {
        return redisDataContainer[user] ?: error("unavailable database container ${user}")
    }

    /**
     *  移除数据容器
     */
    fun removeRedisDataContainer(user: String) {
        redisDataContainer.remove(user)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        contextRegistration.getAndSet(null)?.close()
        runCatching { connection?.close() }
        runCatching { connector?.close() }
        runCatching { (database.dataSource as? AutoCloseable)?.close() }
        connection = null
        connector = null
        redisDataContainer.clear()
    }
}

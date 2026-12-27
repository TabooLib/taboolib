package taboolib.expansion

import taboolib.common.io.newFile
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.function.getDataFolder
import taboolib.common.platform.function.pluginId
import taboolib.library.configuration.ConfigurationSection
import taboolib.module.configuration.Configuration
import taboolib.module.database.HostSQL
import java.io.File
import java.util.*
import java.util.concurrent.ConcurrentHashMap

private class PlayerDatabaseState {
    @Volatile
    var playerDatabase: Database? = null
    val playerDataContainer = ConcurrentHashMap<UUID, DataContainer>()
    val playerAutoDataContainer = ConcurrentHashMap<UUID, AutoDataContainer>()
}

private val PLAYER_DB_STATE_KEY = taboolib.common.runtime.ContextKey.of<PlayerDatabaseState>("PlayerDatabase.state")

private fun currentPlayerDbState(): PlayerDatabaseState {
    val ctx = taboolib.common.TabooLib.activeContext()
    return ctx.getOrPut(PLAYER_DB_STATE_KEY) {
        PlayerDatabaseState().also { state ->
            ctx.registerCloseableOnce(PLAYER_DB_STATE_KEY, AutoCloseable {
                state.playerDataContainer.clear()
                state.playerAutoDataContainer.clear()
                state.playerDatabase = null
            })
        }
    }
}

/**
 * 玩家数据库实例。
 */
var playerDatabase: Database?
    get() = currentPlayerDbState().playerDatabase
    set(value) { currentPlayerDbState().playerDatabase = value }

/**
 * 玩家数据容器。
 */
val playerDataContainer: ConcurrentHashMap<UUID, DataContainer>
    get() = currentPlayerDbState().playerDataContainer

/**
 * 玩家自动数据容器。
 */
val playerAutoDataContainer: ConcurrentHashMap<UUID, AutoDataContainer>
    get() = currentPlayerDbState().playerAutoDataContainer

/**
 * 设置玩家数据库
 *
 * @param conf 配置部分
 * @param table 表名，默认从配置中获取
 * @param flags 额外的数据库连接标志
 * @param clearFlags 是否清除现有标志
 * @param ssl SSL 模式
 */
fun setupPlayerDatabase(
    conf: ConfigurationSection,
    table: String = conf.getString("table", "")!!,
    flags: List<String> = emptyList(),
    clearFlags: Boolean = false,
    ssl: String? = null,
) {
    val hostSQL = HostSQL(conf)
    if (clearFlags) {
        hostSQL.flags.clear()
    }
    hostSQL.flags.addAll(flags)
    if (ssl != null) {
        hostSQL.flags -= "useSSL=false"
        hostSQL.flags += "sslMode=$ssl"
    }
    playerDatabase = Database(TypeSQL(hostSQL, table))
}

/**
 * 设置玩家数据库
 *
 * @param host 主机地址
 * @param port 端口号
 * @param user 用户名
 * @param password 密码
 * @param database 数据库名
 * @param table 表名
 * @param flags 额外的数据库连接标志
 * @param clearFlags 是否清除现有标志
 * @param ssl SSL 模式
 */
fun setupPlayerDatabase(
    host: String = "localhost",
    port: Int = 3306,
    user: String = "root",
    password: String = "root",
    database: String = "minecraft",
    table: String = "${pluginId.lowercase()}_database",
    flags: List<String> = emptyList(),
    clearFlags: Boolean = false,
    ssl: String? = null,
) {
    val conf = Configuration.fromMap(mapOf("host" to host, "port" to port, "user" to user, "password" to password, "database" to database, "table" to table))
    setupPlayerDatabase(conf, table, flags, clearFlags, ssl)
}

/**
 * 构建玩家数据库
 *
 * @param conf 配置部分
 * @param table 表名，默认从配置中获取
 * @param flags 额外的数据库连接标志
 * @param clearFlags 是否清除现有标志
 * @param ssl SSL 模式
 * @return 数据库实例
 */
fun buildPlayerDatabase(
    conf: ConfigurationSection,
    table: String = conf.getString("table", "")!!,
    flags: List<String> = emptyList(),
    clearFlags: Boolean = false,
    ssl: String? = null,
): Database {
    val hostSQL = HostSQL(conf)
    if (clearFlags) {
        hostSQL.flags.clear()
    }
    hostSQL.flags.addAll(flags)
    if (ssl != null) {
        hostSQL.flags -= "useSSL=false"
        hostSQL.flags += "sslMode=$ssl"
    }
    return Database(TypeSQL(hostSQL, table))
}

/**
 * 设置玩家 SQLite 数据库
 *
 * @param file 数据库文件
 */
fun setupPlayerDatabase(file: File = newFile(getDataFolder(), "data.db")) {
    playerDatabase = Database(TypeSQLite(file))
}

/**
 * 设置玩家 SQLite 数据库
 *
 * @param file 数据库文件
 * @param tableName 表名
 */
fun setupPlayerDatabase(file: File = newFile(getDataFolder(), "data.db"), tableName: String) {
    playerDatabase = Database(TypeSQLite(file, tableName))
}

/**
 * 构建玩家 SQLite 数据库
 *
 * @param file 数据库文件
 * @param table 表名
 * @return 数据库实例
 */
fun buildPlayerDatabase(file: File = newFile(getDataFolder(), "data.db"), table: String): Database {
    return Database(TypeSQLite(file, table))
}

/**
 * 获取玩家的数据容器
 *
 * @return 数据容器
 * @throws IllegalStateException 如果数据容器不可用
 */
fun ProxyPlayer.getDataContainer(): DataContainer {
    return playerDataContainer[uniqueId] ?: error("unavailable")
}

/**
 * 为玩家设置数据容器
 *
 * @param usernameMode 是否使用用户名模式
 */
fun ProxyPlayer.setupDataContainer(usernameMode: Boolean = false) {
    val user = if (usernameMode) name else uniqueId.toString()
    playerDataContainer[uniqueId] = DataContainer(user, playerDatabase!!)
}

/**
 * 为 UUID 设置玩家数据容器
 */
fun UUID.setupPlayerDataContainer() {
    playerDataContainer[this] = DataContainer(this.toString(), playerDatabase!!)
}

/**
 * 获取 UUID 对应的玩家数据容器
 *
 * @return 数据容器
 * @throws IllegalStateException 如果数据容器不可用
 */
fun UUID.getPlayerDataContainer(): DataContainer {
    return playerDataContainer[this] ?: error("unavailable")
}

/**
 * 释放 UUID 对应的玩家数据容器
 */
fun UUID.releasePlayerDataContainer() {
    playerDataContainer.remove(this)
}

/**
 * 释放玩家的数据容器
 */
fun ProxyPlayer.releaseDataContainer() {
    playerDataContainer.remove(uniqueId)
}

/**
 * 获取 UUID 对应的自动数据容器
 *
 * @return 自动数据容器
 */
fun UUID.getAutoDataContainer(): AutoDataContainer {
    return playerAutoDataContainer.computeIfAbsent(this) {
        AutoDataContainer(this.toString(), playerDatabase!!)
    }
}

/**
 * 释放 UUID 对应的自动数据容器
 */
fun UUID.releaseAutoDataContainer() {
    playerAutoDataContainer.remove(this)
}
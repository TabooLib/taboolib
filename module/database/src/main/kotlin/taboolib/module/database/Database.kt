package taboolib.module.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import taboolib.common.TabooLib
import taboolib.common.env.RuntimeDependencies
import taboolib.common.env.RuntimeDependency
import taboolib.common.io.newFile
import taboolib.common.platform.function.getDataFolder
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.module.configuration.ConfigLoader
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type
import java.io.File
import java.nio.charset.StandardCharsets
import javax.sql.DataSource

@RuntimeDependencies(
    RuntimeDependency(
        "!org.slf4j:slf4j-api:2.0.8",
        test = "!org.slf4j_2_0_8.LoggerFactory",
        relocate = ["!org.slf4j", "!org.slf4j_2_0_8"],
        transitive = false
    ),
    RuntimeDependency(
        "!com.zaxxer:HikariCP:4.0.3",
        test = "!com.zaxxer.hikari_4_0_3.HikariDataSource",
        relocate = ["!com.zaxxer.hikari", "!com.zaxxer.hikari_4_0_3", "!org.slf4j", "!org.slf4j_2_0_8"],
        transitive = false
    ),
    RuntimeDependency(
        "!com.mysql:mysql-connector-j:8.4.0",
        test = "!com.mysql.cj.jdbc.Driver",
        transitive = false
    )
)
object Database {

    private val SETTINGS_KEY = ContextKey.of<Configuration>("Database.settingsFile")

    @Volatile
    private var fallbackSettingsFile: Configuration? = null

    /**
     * 按需按插件上下文懒加载 datasource.yml，避免未启用数据库的插件目录产生多余配置文件。
     */
    var settingsFile: Configuration
        get() {
            val ctx = TabooLib.activeContextOrNull()
            if (ctx != null) {
                return settingsFileFor(ctx)
            }
            return fallbackSettingsFile ?: loadDefaultConfiguration().also { fallbackSettingsFile = it }
        }
        set(value) {
            val ctx = TabooLib.activeContextOrNull()
            if (ctx != null) {
                ctx.put(SETTINGS_KEY, value)
            } else {
                fallbackSettingsFile = value
            }
        }

    fun settingsFileFor(ctx: PluginContext): Configuration {
        ctx.get(SETTINGS_KEY)?.let { return it }
        ConfigLoader.filesFor(ctx)["datasource.yml"]?.configuration?.let {
            ctx.put(SETTINGS_KEY, it)
            return it
        }
        return ctx.getOrPut(SETTINGS_KEY) {
            loadContextConfiguration(ctx)
        }
    }

    private fun loadContextConfiguration(ctx: PluginContext): Configuration {
        val dataFolder = runCatching { getDataFolder(ctx) }.getOrNull()
        if (dataFolder != null) {
            val target = File(dataFolder, "datasource.yml")
            if (target.isFile && target.length() > 0L) {
                return Configuration.loadFromFile(target)
            }
            val bytes = readBundledDatasourceBytes(ctx)
            if (bytes != null) {
                return runCatching {
                    newFile(target).writeBytes(bytes)
                    Configuration.loadFromFile(target)
                }.getOrElse {
                    Configuration.loadFromString(bytes.toString(StandardCharsets.UTF_8), Type.YAML)
                }
            }
        }
        return loadDefaultConfiguration()
    }

    private fun loadDefaultConfiguration(): Configuration {
        val bytes = readBundledDatasourceBytes(null)
        return if (bytes != null) {
            Configuration.loadFromString(bytes.toString(StandardCharsets.UTF_8), Type.YAML)
        } else {
            Configuration.empty(Type.YAML)
        }
    }

    private fun readBundledDatasourceBytes(ctx: PluginContext?): ByteArray? {
        ctx?.pluginClassLoader?.getResourceAsStream("datasource.yml")?.use { return it.readBytes() }
        return Database::class.java.classLoader?.getResourceAsStream("datasource.yml")?.use { it.readBytes() }
    }

    /**
     * 创建一个关闭数据库连接的回调函数
     */
    fun prepareClose(func: Runnable) {
        Host.registerCloseCallback(func)
    }

    /**
     * 创建一个数据库连接池
     */
    fun createDataSource(host: Host<*>, hikariConfig: HikariConfig? = null): DataSource {
        return HikariDataSource(hikariConfig ?: createHikariConfig(host))
    }

    /**
     * 不使用配置文件创建一个数据库连接池
     */
    fun createDataSourceWithoutConfig(host: Host<*>): DataSource {
        val config = HikariConfig()
        config.applyHost(host)
        return HikariDataSource(config)
    }

    /**
     * 创建一个 Hikari 配置
     */
    fun createHikariConfig(host: Host<*>): HikariConfig {
        val config = HikariConfig()
        config.applyHost(host)
        config.isAutoCommit = settingsFile.getBoolean("DefaultSettings.AutoCommit", true)
        config.minimumIdle = settingsFile.getInt("DefaultSettings.MinimumIdle", 1)
        config.maximumPoolSize = settingsFile.getInt("DefaultSettings.MaximumPoolSize", 10)
        config.validationTimeout = settingsFile.getLong("DefaultSettings.ValidationTimeout", 5000)
        config.connectionTimeout = settingsFile.getLong("DefaultSettings.ConnectionTimeout", 30000)
        config.idleTimeout = settingsFile.getLong("DefaultSettings.IdleTimeout", 600000)
        config.maxLifetime = settingsFile.getLong("DefaultSettings.MaxLifetime", 1800000)
        config.keepaliveTime = settingsFile.getLong("DefaultSettings.KeepaliveTime", 300000)
        if (settingsFile.contains("DefaultSettings.ConnectionTestQuery")) {
            config.connectionTestQuery = settingsFile.getString("DefaultSettings.ConnectionTestQuery")
        }
        if (settingsFile.contains("DefaultSettings.DataSourceProperty")) {
            settingsFile.getConfigurationSection("DefaultSettings.DataSourceProperty")?.getKeys(false)?.forEach { key ->
                config.addDataSourceProperty(key, settingsFile.getString("DefaultSettings.DataSourceProperty.$key"))
            }
        }
        return config
    }

    private fun HikariConfig.applyHost(host: Host<*>) {
        when (host) {
            is HostSQL -> {
                jdbcUrl = host.connectionUrl
                username = host.user
                password = host.password
            }
            is HostPostgreSQL -> {
                jdbcUrl = host.connectionUrl
                username = host.user
                password = host.password
            }
            // SQLite 连接初始化：开启 WAL、busy_timeout、synchronous，降低多线程写冲突概率
            // WAL 让写不阻塞读，busy_timeout 让写冲突排队等待而非立刻 SQLITE_BUSY
            // SQLite 仍是文件级写锁，应用层仍应串行写库；这里只降低偶发冲突
            is HostSQLite -> {
                jdbcUrl = "${host.connectionUrl}?journal_mode=WAL&busy_timeout=5000&synchronous=NORMAL"
            }
            else -> {
                jdbcUrl = host.connectionUrl?.takeIf { it.isNotBlank() } ?: error("Unsupported host: $host")
            }
        }
        driverClassName = host.driverClass
    }
}

package taboolib.expansion.tool

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.KotlinFeature
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.env.JarRelocation
import taboolib.common.env.RuntimeDependencies
import taboolib.common.env.RuntimeDependency
import taboolib.common.env.RuntimeEnv
import taboolib.common.platform.Awake
import taboolib.common.platform.Schedule
import taboolib.common.platform.function.warning
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.ScopedContext
import taboolib.expansion.AlkaidRedis
import taboolib.expansion.SingleRedisConnection
import taboolib.expansion.SingleRedisConnector
import taboolib.expansion.fromConfig
import taboolib.module.configuration.Configuration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit


/**
 *  更快捷的使用 Redis 只需要 link() 即可初始化工具
 *  使用 get() set() del() 来操作缓存
 *  使用 getObject() setCacheObject() 来操作对象缓存 -- 基于 Jackson-Kotlin
 *  使用 setExpire() setEx() 来设置过期时间
 *  使用 delPrefix() 来删除某个前缀的所有key
 *  使用 jsonMapper() 来获取 序列化工具 -- 基于 Jackson-Kotlin
 */
@RuntimeDependencies(
    RuntimeDependency(
        "!com.fasterxml.jackson.core:jackson-core:2.17.2",
        test = "!com.fasterxml.jackson.databind.ObjectMapper",
        transitive = false
    ),
    RuntimeDependency(
        "!com.fasterxml.jackson.core:jackson-databind:2.17.2",
        test = "!com.fasterxml.jackson.databind.ObjectMapper",
        transitive = false
    ),
    RuntimeDependency(
        "!com.fasterxml.jackson.core:jackson-annotations:2.17.2",
        test = "!com.fasterxml.jackson.annotation.JsonView",
        transitive = false
    ),
)
object RedisCache {

    @Awake(LifeCycle.LOAD)
    fun load() {
        try {
            Class.forName("com.fasterxml.jackson.module.kotlin.KotlinModule", false, RedisCache::class.java.classLoader)
            return
        } catch (_: ClassNotFoundException) {
        }
        val rel = ArrayList<JarRelocation>()
        val relocatedKt = RuntimeEnv.getRelocatedKotlinPackage()
        if (relocatedKt != RuntimeEnv.KOTLIN_ID) {
            rel.add(JarRelocation(RuntimeEnv.KOTLIN_ID + ".", "$relocatedKt."))
        }
        val relocatedCoroutines = RuntimeEnv.getRelocatedKotlinCoroutinesPackage()
        if (relocatedCoroutines != RuntimeEnv.KOTLIN_COROUTINES_ID) {
            rel.add(JarRelocation(RuntimeEnv.KOTLIN_COROUTINES_ID + ".", "$relocatedCoroutines."))
        }
        // 共享核类自身引用 KotlinModule，必须挂载到共享核 ClassLoader 而非单插件 ClassLoader
        RuntimeEnv.ENV_DEPENDENCY.loadDependency(
            "com.fasterxml.jackson.module:jackson-module-kotlin:2.17.2",
            false,
            rel,
            attachToSharedCore = true
        )
    }

    private class State {
        var connector: SingleRedisConnector? = null
        var connection: SingleRedisConnection? = null
        @Volatile
        var isEnable: Boolean = false
        val cache = ConcurrentHashMap<String, CacheData>()
    }

    private val STATE_KEY = ContextKey.of<State>("RedisCache.state")

    private fun currentState(): State {
        val ctx = TabooLib.activeContext()
        return ctx.getOrPut(STATE_KEY) {
            State().also { state ->
                ctx.registerCloseableOnce(STATE_KEY, java.lang.AutoCloseable { releaseState(state) })
            }
        }
    }

    private fun releaseState(state: State) {
        runCatching { state.connection?.close() }
        runCatching { state.connector?.close() }
        state.connection = null
        state.connector = null
        state.isEnable = false
        state.cache.clear()
    }

    private var connector: SingleRedisConnector?
        get() = currentState().connector
        set(value) { currentState().connector = value }

    private var redisConnection: SingleRedisConnection?
        get() = currentState().connection
        set(value) { currentState().connection = value }

    private var isEnable: Boolean
        get() = currentState().isEnable
        set(value) { currentState().isEnable = value }

    private val cache: ConcurrentHashMap<String, CacheData>
        get() = currentState().cache

    @Awake(LifeCycle.DISABLE)
    fun close() {
        val ctx = TabooLib.activeContextOrNull() ?: return
        ctx.get(STATE_KEY)?.let { releaseState(it) }
    }

    data class CacheData(
        var value: String,
        var overTime: Long = -1
    )

    val json by lazy {
        val kotlinModule = KotlinModule.Builder()
            .configure(KotlinFeature.NullIsSameAsDefault, true)
            .build()
        JsonMapper.builder()
            .addModule(kotlinModule)
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .build()
    }

    // 这里使用了Jackson-Kotlin
    // https://github.com/FasterXML/jackson-module-kotlin
    fun jsonMapper(): ObjectMapper {
        return json
    }

    /**
     * 定时清理过期本地缓存
     */
    @Schedule(delay = 1200, period = 1200, async = true)
    fun check() {
        val ctx = TabooLib.activeContextOrNull() ?: return
        if (ctx.isClosed || isEnable) return
        val now = System.currentTimeMillis()
        cache.entries.removeIf { (_, data) ->
            data.overTime > 0L && data.overTime < now
        }
    }

    /**
     * 链接 Redis
     * @param configuration 配置文件
     * redis:
     *   # 是否启用redis 不启用则使用内部缓存
     *   enable: false
     *   host: localhost
     *   port: 6379
     *   #使用账号密码模式时取消注释
     *   #user: user
     *   #password: password
     *   connect: 32
     *   timeout: 1000
     */
    fun link(configuration: Configuration) {
        val redis = configuration.getConfigurationSection("redis") ?: return
        if (redis.getBoolean("enable")) {
            var newConnector: SingleRedisConnector? = null
            var newConnection: SingleRedisConnection? = null
            try {
                newConnector = AlkaidRedis.create().fromConfig(redis)
                newConnection = newConnector.connect().connection()
                newConnection.setEx("test", "test", 1, TimeUnit.SECONDS)
                runCatching { redisConnection?.close() }
                runCatching { connector?.close() }
                connector = newConnector
                redisConnection = newConnection
                isEnable = true
            } catch (ex: Exception) {
                runCatching { newConnection?.close() }
                runCatching { newConnector?.close() }
                isEnable = false
                runCatching { warning("Failed to connect RedisCache, falling back to local cache: ${ex.message}") }
            }
        } else {
            runCatching { redisConnection?.close() }
            runCatching { connector?.close() }
            redisConnection = null
            connector = null
            isEnable = false
        }
    }

    /**
     * 安全获取connection失败要重连
     */
    private fun getConnection(): SingleRedisConnection {
        val conn = redisConnection
        if (conn != null) {
            return conn
        }
        val c = connector ?: error("RedisCache is not linked")
        return c.connect().connection().also { redisConnection = it }
    }

    /**
     * 获取缓存
     */
    fun get(key: String): String? {
        return if (isEnable) {
            getConnection()[key]
        } else {
            cache[key]?.let {
                if (it.overTime == -1L || it.overTime > System.currentTimeMillis()) {
                    it.value
                } else {
                    cache.remove(key)
                    null
                }
            }
        }
    }

    /**
     * 获取缓存对象
     */
    inline fun <reified T> getObject(key: String): T? {
        val value = get(key) ?: return null
        return jsonMapper().readValue(value, T::class.java)
    }

    /**
     * 设置不过期的缓存
     */
    fun set(key: String, value: String) {
        if (isEnable) {
            getConnection()[key] = value
        } else {
            cache[key] = CacheData(value)
        }
    }

    /**
     * 设置缓存对象
     */
    fun setCacheObject(key: String, value: Any) {
        set(key, jsonMapper().writeValueAsString(value))
    }

    /**
     * 设置缓存对象
     */
    fun setCacheObject(key: String, value: Any, seconds: Long, timeUnit: TimeUnit) {
        setEx(key, jsonMapper().writeValueAsString(value), seconds, timeUnit)
    }

    /**
     * 删除缓存
     */
    fun del(key: String) {
        if (isEnable) {
            getConnection().delete(key)
        } else {
            cache.remove(key)
        }
    }

    /**
     * 删除某个前缀的所有key
     */
    fun delPrefix(prefix: String) {
        if (isEnable) {
            val script = """
                local cursor = "0"
                repeat
                    local result = redis.call('SCAN', cursor, 'MATCH', ARGV[1])
                    cursor = result[1]
                    local keys = result[2]
                    for i, key in ipairs(keys) do
                        redis.call('DEL', key)
                    end
                until cursor == "0"
            """.trimIndent()

            getConnection().eval(script, emptyList(), listOf("${prefix}*"))
        } else {
            cache.keys.forEach {
                if (it.startsWith(prefix)) {
                    cache.remove(it)
                }
            }
        }
    }

    /**
     * 设置过期时间
     */
    fun setExpire(key: String, seconds: Long, timeUnit: TimeUnit) {
        if (isEnable) {
            getConnection().expire(key, seconds, timeUnit)
        } else {
            cache[key]?.overTime = System.currentTimeMillis() + timeUnit.toMillis(seconds)
        }
    }

    /**
     * 设置带过期时间的缓存
     */
    fun setEx(key: String, value: String, seconds: Long, timeUnit: TimeUnit) {
        if (isEnable) {
            getConnection().setEx(key, value, seconds, timeUnit)
        } else {
            cache[key] = CacheData(value, System.currentTimeMillis() + timeUnit.toMillis(seconds))
        }
    }

}

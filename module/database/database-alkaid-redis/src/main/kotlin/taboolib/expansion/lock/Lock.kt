package taboolib.expansion.lock

import taboolib.common.TabooLib
import taboolib.common.platform.function.submit
import taboolib.expansion.IRedisConnection
import java.util.UUID

/**
 *  分布式Lock
 */
class Lock(val connection: IRedisConnection, lockName: String) {

    val lockName = lockName
        get() = prefixName("taboo_redis_lock__lock", field)

    var internalLockLeaseTime = 30L

    private val lockToken = UUID.randomUUID().toString()

    @Volatile
    private var start = false
    @Volatile
    private var watchDog = false
    private val ownerCtx = TabooLib.activeContextOrNull()

    fun tryLock(): Boolean {
        try {
            val luaScripts = "if redis.call('setnx',KEYS[1],ARGV[1]) == 1 then redis.call('expire',KEYS[1],ARGV[2]) return 1 else return 0 end"
            val keys: MutableList<String> = ArrayList()
            val values: MutableList<String> = ArrayList()
            keys.add(lockName)
            values.add(lockToken)
            values.add(internalLockLeaseTime.toString())
            connection.eval(luaScripts, keys, values)?.let {
                if (it == 1L) {
                    start = true
                    watchDog = true
                    extended()
                }
                return it == 1L
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return false
    }

    fun unlock() {
        watchDog = false
        start = false
        try {
            val luaScript = "if redis.call('get',KEYS[1]) == false then return 1 " +
                    "elseif redis.call('get',KEYS[1]) == ARGV[1] then " +
                    "return redis.call('del',KEYS[1]) else return 2 end"
            val eval = connection.eval(luaScript, listOf(lockName), listOf(lockToken))?.toString()
            if (eval != "1") {
                throw RuntimeException("解锁失败,key:$lockName")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            throw RuntimeException("unLocking error, key:$lockName")
        }
    }

    fun extended() {
        if (!start) {
            return
        }
        try {
            val ctx = ownerCtx ?: TabooLib.activeContextOrNull()
            val runner: taboolib.common.platform.service.PlatformExecutor.PlatformTask.() -> Unit = {
                if ((ctx != null && ctx.isClosed) || !watchDog || !connection.contains(lockName)) {
                    cancel()
                } else {
                    val luaScript = "if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('expire',KEYS[1],ARGV[2]) else return 0 end"
                    val eval = connection.eval(luaScript, listOf(lockName), listOf(lockToken, internalLockLeaseTime.toString()))?.toString()
                    if (eval != "1") {
                        cancel()
                    }
                }
            }
            if (ctx != null) {
                submit(async = true, period = 20, executor = runner, ctx = ctx)
            } else {
                submit(async = true, period = 20, executor = runner)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            throw RuntimeException("延长锁的有效时间发生错误，key:$lockName")
        }
    }

    fun prefixName(prefix: String, name: String): String {
        return if (name.contains("{")) "$prefix:$name" else "$prefix:{$name}"
    }
}

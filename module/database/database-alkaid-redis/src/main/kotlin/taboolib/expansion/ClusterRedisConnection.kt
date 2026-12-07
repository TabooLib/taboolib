/*
 * Copyright 2022 Alkaid
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *           http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package taboolib.expansion

import redis.clients.jedis.JedisPubSub
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ClusterRedisConnection(val connector: ClusterRedisConnector) : Closeable, IRedisConnection {

    private val service: ExecutorService = Executors.newCachedThreadPool()
    private val closed = AtomicBoolean(false)
    private val activeSubscriptions = CopyOnWriteArrayList<Closeable>()

    init {
        TabooLib.activeContextOrNull()?.addCloseable(this)
    }

    internal companion object {

        private val RESOURCES_KEY = ContextKey.of<CopyOnWriteArrayList<Closeable>>("ClusterRedisConnection.resources")

        internal fun resourcesFor(ctx: PluginContext): CopyOnWriteArrayList<Closeable> {
            return ctx.getOrPut(RESOURCES_KEY) { CopyOnWriteArrayList() }
        }

        val resources: CopyOnWriteArrayList<Closeable>
            get() = resourcesFor(TabooLib.activeContext())

        @Awake(LifeCycle.DISABLE)
        private fun onDisable() {
            val ctx = TabooLib.activeContextOrNull() ?: return
            val list = ctx.get(RESOURCES_KEY) ?: return
            list.forEach { runCatching { it.close() } }
            list.clear()
        }
    }

    override fun eval(script: String, keys: List<String>, args: List<String>): Any? {
        return connector.cluster.eval(script, keys, args)
    }

    override fun eval(script: String, keyC: Int, args: List<String>): Any? {
        return connector.cluster.eval(script, keyC, *args.toTypedArray())
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeSubscriptions.forEach { runCatching { it.close() } }
        activeSubscriptions.clear()
        runCatching { connector.close() }
        service.shutdownNow()
        runCatching { service.awaitTermination(5, TimeUnit.SECONDS) }
    }

    override fun set(key: String, value: String?) {
        if (value == null) {
            delete(key)
            return
        }
        connector.cluster.set(key, value)
    }

    override fun setNx(key: String, value: String?) {
        if (value == null) {
            delete(key)
            return
        }
        connector.cluster.setnx(key, value)
    }

    override fun setEx(key: String, value: String?, seconds: Long, timeUnit: TimeUnit) {
        if (value == null) {
            delete(key)
            return
        }
        connector.cluster.setex(key, timeUnit.toSeconds(seconds), value)
    }

    override fun get(key: String): String? {
        return connector.cluster.get(key)
    }

    override fun delete(key: String) {
        connector.cluster.del(key)
    }

    override fun expire(key: String, value: Long, timeUnit: TimeUnit) {
        connector.cluster.expire(key, timeUnit.toSeconds(value))
    }

    override fun contains(key: String): Boolean {
        return connector.cluster.exists(key)
    }

    override fun publish(channel: String, message: Any) {
        if (message is String) {
            connector.cluster.publish(channel, message)
        } else {
            connector.cluster.publish(channel, Configuration.serialize(message, Type.FAST_JSON).toString())
        }

    }

    override fun subscribe(vararg channel: String, patternMode: Boolean, func: RedisMessage.() -> Unit) {
        val ctx = TabooLib.activeContextOrNull()
        val cancelled = AtomicBoolean(false)
        val pubSub = createPubSub(patternMode, ctx, cancelled, func)
        val closer = object : Closeable {
            override fun close() {
                if (cancelled.compareAndSet(false, true)) {
                    activeSubscriptions.remove(this)
                    runCatching {
                        if (patternMode) pubSub.punsubscribe() else pubSub.unsubscribe()
                    }
                }
            }
        }
        activeSubscriptions.add(closer)
        if (ctx != null) {
            resourcesFor(ctx).add(closer)
            ctx.addCloseable(closer)
        }
        service.submit {
            try {
                if (cancelled.get() || closed.get() || (ctx != null && ctx.isClosed)) {
                    return@submit
                }
                if (patternMode) {
                    connector.cluster.psubscribe(pubSub, *channel)
                } else {
                    connector.cluster.subscribe(pubSub, *channel)
                }
            } catch (e: Exception) {
                if (!cancelled.get() && !closed.get()) {
                    e.printStackTrace()
                }
            }
        }
    }

    override fun createPubSub(patternMode: Boolean, func: RedisMessage.() -> Unit): JedisPubSub {
        val ctx = TabooLib.activeContextOrNull()
        val cancelled = AtomicBoolean(false)
        val pubSub = createPubSub(patternMode, ctx, cancelled, func)
        val closer = object : Closeable {
            override fun close() {
                if (cancelled.compareAndSet(false, true)) {
                    activeSubscriptions.remove(this)
                    runCatching {
                        if (patternMode) pubSub.punsubscribe() else pubSub.unsubscribe()
                    }
                }
            }
        }
        activeSubscriptions.add(closer)
        if (ctx != null) {
            resourcesFor(ctx).add(closer)
            ctx.addCloseable(closer)
        }
        return pubSub
    }

    private fun createPubSub(
        patternMode: Boolean,
        ctx: PluginContext?,
        cancelled: AtomicBoolean,
        func: RedisMessage.() -> Unit,
    ): JedisPubSub {
        return object : JedisPubSub() {
            private fun isInactive(): Boolean = cancelled.get() || closed.get() || (ctx != null && ctx.isClosed)

            private fun dispatch(ch: String, msg: String) {
                if (isInactive()) {
                    runCatching { if (patternMode) punsubscribe() else unsubscribe() }
                    return
                }
                try {
                    val message = RedisMessage(ch, msg, this, patternMode)
                    if (ctx != null) {
                        ScopedContext.runWith(ctx) { func(message) }
                    } else {
                        func(message)
                    }
                } catch (ex: Throwable) {
                    ex.printStackTrace()
                }
            }

            override fun onSubscribe(channel: String, subscribedChannels: Int) {
                if (isInactive()) {
                    runCatching { unsubscribe() }
                }
            }

            override fun onPSubscribe(pattern: String, subscribedChannels: Int) {
                if (isInactive()) {
                    runCatching { punsubscribe() }
                }
            }

            override fun onMessage(ch: String, msg: String) {
                dispatch(ch, msg)
            }

            override fun onPMessage(pattern: String, ch: String, msg: String) {
                dispatch(ch, msg)
            }
        }
    }

    override fun sadd(key: String, vararg value: String): Long {
        return connector.cluster.sadd(key, *value)
    }

    override fun srem(key: String, vararg value: String): Long {
        return connector.cluster.srem(key, *value)
    }

    override fun scard(key: String): Long {
        return connector.cluster.scard(key)
    }

    override fun smembers(key: String): Set<String> {
        return connector.cluster.smembers(key)
    }

    override fun sismember(key: String, value: String): Boolean {
        return connector.cluster.sismember(key, value)
    }

    override fun incr(key: String): Long {
        return connector.cluster.incr(key)
    }

    override fun incrBy(key: String, value: Long): Long {
        return connector.cluster.incrBy(key, value)
    }

    override fun incrByFloat(key: String, value: Double): Double {
        return connector.cluster.incrByFloat(key, value)
    }

    override fun decr(key: String): Long {
        return connector.cluster.decr(key)
    }

    override fun decrBy(key: String, value: Long): Long {
        return connector.cluster.decrBy(key, value)
    }

    override fun hset(key: String, field: String, value: String): Long {
        return connector.cluster.hset(key, field, value)
    }

    override fun hget(key: String, field: String): String? {
        return connector.cluster.hget(key, field)
    }

    override fun hdel(key: String, vararg field: String): Long {
        return connector.cluster.hdel(key, *field)
    }

    override fun hgetAll(key: String): Map<String, String> {
        return connector.cluster.hgetAll(key)
    }

    override fun hexists(key: String, field: String): Boolean {
        return connector.cluster.hexists(key, field)
    }

    override fun hkeys(key: String): Set<String> {
        return connector.cluster.hkeys(key)
    }

    override fun hvals(key: String): List<String> {
        return connector.cluster.hvals(key)
    }

    override fun hlen(key: String): Long {
        return connector.cluster.hlen(key)
    }

    override fun hincrBy(key: String, field: String, value: Long): Long {
        return connector.cluster.hincrBy(key, field, value)
    }

    override fun hincrByFloat(key: String, field: String, value: Double): Double {
        return connector.cluster.hincrByFloat(key, field, value)
    }

    override fun hmset(key: String, hash: Map<String, String>) {
        connector.cluster.hmset(key, hash)
    }

    override fun hmget(key: String, vararg fields: String): List<String?> {
        return connector.cluster.hmget(key, *fields)
    }

    override fun lpush(key: String, vararg values: String): Long {
        return connector.cluster.lpush(key, *values)
    }

    override fun rpush(key: String, vararg values: String): Long {
        return connector.cluster.rpush(key, *values)
    }

    override fun lpop(key: String): String? {
        return connector.cluster.lpop(key)
    }

    override fun rpop(key: String): String? {
        return connector.cluster.rpop(key)
    }

    override fun lrange(key: String, start: Long, stop: Long): List<String> {
        return connector.cluster.lrange(key, start, stop)
    }

    override fun llen(key: String): Long {
        return connector.cluster.llen(key)
    }

    override fun lindex(key: String, index: Long): String? {
        return connector.cluster.lindex(key, index)
    }

    override fun lset(key: String, index: Long, value: String) {
        connector.cluster.lset(key, index, value)
    }

    override fun ttl(key: String): Long {
        return connector.cluster.ttl(key)
    }

    override fun pttl(key: String): Long {
        return connector.cluster.pttl(key)
    }

    override fun keys(pattern: String): Set<String> {
        // 集群模式下 keys 命令需要特殊处理，这里简化处理
        return connector.cluster.keys(pattern)
    }

    override fun type(key: String): String {
        return connector.cluster.type(key)
    }
}

package taboolib.expansion

import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.async.RedisAsyncCommands
import io.lettuce.core.api.reactive.RedisReactiveCommands
import io.lettuce.core.api.sync.RedisCommands
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection
import io.lettuce.core.codec.StringCodec
import io.lettuce.core.masterreplica.MasterReplica
import io.lettuce.core.masterreplica.StatefulRedisMasterReplicaConnection
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import io.lettuce.core.pubsub.api.async.RedisPubSubAsyncCommands
import io.lettuce.core.pubsub.api.reactive.RedisPubSubReactiveCommands
import io.lettuce.core.pubsub.api.sync.RedisPubSubCommands
import io.lettuce.core.resource.DefaultClientResources
import io.lettuce.core.support.AsyncConnectionPoolSupport
import io.lettuce.core.support.BoundedAsyncPool
import io.lettuce.core.support.ConnectionPoolSupport
import org.apache.commons.pool2.impl.GenericObjectPool
import taboolib.common.TabooLib
import taboolib.common.platform.function.warning
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.t
import taboolib.expansion.lettuce.IRedisChannel
import taboolib.expansion.lettuce.IRedisClient
import taboolib.expansion.lettuce.IRedisCommand
import taboolib.expansion.lettuce.IRedisPubSub
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

@Suppress("DuplicatedCode")
class LettuceRedisClient(val redisConfig: LettuceRedisConfig) : IRedisClient, IRedisChannel, IRedisCommand, IRedisPubSub {

    @Volatile
    var client: RedisClient? = null
    @Volatile
    var pool: GenericObjectPool<StatefulRedisConnection<String, String>>? = null
    @Volatile
    var asyncPool: BoundedAsyncPool<StatefulRedisConnection<String, String>>? = null
    @Volatile
    var masterReplicaPool: GenericObjectPool<StatefulRedisMasterReplicaConnection<String, String>>? = null
    @Volatile
    var masterAsyncReplicaPool: BoundedAsyncPool<StatefulRedisMasterReplicaConnection<String, String>>? = null
    @Volatile
    var pubSubConnection: StatefulRedisPubSubConnection<String, String>? = null
    @Volatile
    var resources: DefaultClientResources? = null

    @Volatile
    var enabledSlaves = false
    private val stopped = AtomicBoolean(false)

    override fun start(autoRelease: Boolean): CompletableFuture<Void> {
        val completableFuture = CompletableFuture<Void>()
        stopped.set(false)
        try {
            val resource = DefaultClientResources.builder()
            if (redisConfig.ioThreadPoolSize != 0) {
                resource.ioThreadPoolSize(redisConfig.ioThreadPoolSize)
            }
            if (redisConfig.computationThreadPoolSize != 0) {
                resource.computationThreadPoolSize(redisConfig.computationThreadPoolSize)
            }

            val clientOptions = ClientOptions.builder()
                .autoReconnect(redisConfig.autoReconnect)
                .pingBeforeActivateConnection(redisConfig.pingBeforeActivateConnection)

            if (redisConfig.ssl) {
                clientOptions.sslOptions(redisConfig.sslOptions)
            }
            val uri = redisConfig.redisURIBuilder().build()

            val builtResources = resource.build()
            resources = builtResources
            val createdClient = RedisClient.create(builtResources, uri).apply {
                options = clientOptions.build()
            }
            client = createdClient
            pubSubConnection = createdClient.connectPubSub()
            if (autoRelease) {
                LettuceRedis.clients += this
            }

            if (redisConfig.enableSlaves) {
                enabledSlaves = true
                val slaves = redisConfig.slaves

                masterReplicaPool = ConnectionPoolSupport.createGenericObjectPool(
                    {
                        MasterReplica.connect(createdClient, StringCodec.UTF8, uri).apply {
                            readFrom = slaves.readFrom
                        }
                    },
                    redisConfig.pool.slavesPoolConfig()
                )
                AsyncConnectionPoolSupport.createBoundedObjectPoolAsync(
                    {
                        MasterReplica.connectAsync(createdClient, StringCodec.UTF8, uri).whenComplete { v, _ ->
                            if (v != null) {
                                v.readFrom = slaves.readFrom
                            }
                        }
                    },
                    redisConfig.asyncPool.poolConfig()
                ).whenComplete { poolObj, err ->
                    if (err != null) {
                        runCatching { stop() }
                        completableFuture.completeExceptionally(err)
                    } else if (stopped.get()) {
                        runCatching { poolObj?.close() }
                        completableFuture.completeExceptionally(CancellationException("LettuceRedisClient stopped during startup"))
                    } else {
                        masterAsyncReplicaPool = poolObj
                        completableFuture.complete(null)
                    }
                }
            } else {
                pool = ConnectionPoolSupport.createGenericObjectPool(
                    { createdClient.connect() },
                    redisConfig.pool.poolConfig()
                )
                AsyncConnectionPoolSupport.createBoundedObjectPoolAsync(
                    { createdClient.connectAsync(StringCodec.UTF8, uri) },
                    redisConfig.asyncPool.poolConfig()
                ).whenComplete { poolObj, err ->
                    if (err != null) {
                        runCatching { stop() }
                        completableFuture.completeExceptionally(err)
                    } else if (stopped.get()) {
                        runCatching { poolObj?.close() }
                        completableFuture.completeExceptionally(CancellationException("LettuceRedisClient stopped during startup"))
                    } else {
                        asyncPool = poolObj
                        completableFuture.complete(null)
                    }
                }
            }
        } catch (t: Throwable) {
            runCatching { stop() }
            completableFuture.completeExceptionally(t)
        }
        return completableFuture
    }

    override fun startSync(autoRelease: Boolean) {
        stopped.set(false)
        try {
            val resource = DefaultClientResources.builder()
            if (redisConfig.ioThreadPoolSize != 0) {
                resource.ioThreadPoolSize(redisConfig.ioThreadPoolSize)
            }
            if (redisConfig.computationThreadPoolSize != 0) {
                resource.computationThreadPoolSize(redisConfig.computationThreadPoolSize)
            }

            val clientOptions = ClientOptions.builder()
                .autoReconnect(redisConfig.autoReconnect)
                .pingBeforeActivateConnection(redisConfig.pingBeforeActivateConnection)

            if (redisConfig.ssl) {
                clientOptions.sslOptions(redisConfig.sslOptions)
            }
            val uri = redisConfig.redisURIBuilder().build()

            val builtResources = resource.build()
            resources = builtResources
            val createdClient = RedisClient.create(builtResources, uri).apply {
                options = clientOptions.build()
            }
            client = createdClient
            pubSubConnection = createdClient.connectPubSub()

            if (redisConfig.enableSlaves) {
                enabledSlaves = true
                val slaves = redisConfig.slaves

                masterReplicaPool = ConnectionPoolSupport.createGenericObjectPool(
                    {
                        MasterReplica.connect(createdClient, StringCodec.UTF8, uri).apply {
                            readFrom = slaves.readFrom
                        }
                    },
                    redisConfig.pool.slavesPoolConfig()
                )
                masterAsyncReplicaPool = AsyncConnectionPoolSupport.createBoundedObjectPool(
                    {
                        MasterReplica.connectAsync(createdClient, StringCodec.UTF8, uri).whenComplete { v, _ ->
                            if (v != null) {
                                v.readFrom = slaves.readFrom
                            }
                        }
                    },
                    redisConfig.asyncPool.poolConfig()
                )
            } else {
                pool = ConnectionPoolSupport.createGenericObjectPool(
                    { createdClient.connect() },
                    redisConfig.pool.poolConfig()
                )
                asyncPool = AsyncConnectionPoolSupport.createBoundedObjectPool(
                    { createdClient.connectAsync(StringCodec.UTF8, uri) },
                    redisConfig.asyncPool.poolConfig()
                )
            }
            if (autoRelease) {
                LettuceRedis.clients += this
            }
        } catch (t: Throwable) {
            runCatching { stop() }
            throw t
        }
    }

    override fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        runCatching { pubSubConnection?.close() }
        runCatching { masterAsyncReplicaPool?.close() }
        runCatching { masterReplicaPool?.close() }
        runCatching { asyncPool?.close() }
        runCatching { pool?.close() }
        runCatching { client?.shutdown() }
        runCatching { resources?.shutdown() }
        pubSubConnection = null
        masterAsyncReplicaPool = null
        masterReplicaPool = null
        asyncPool = null
        pool = null
        client = null
        resources = null
    }

    override fun <T> useCommands(block: (RedisCommands<String, String>) -> T): T? {
        return useConnection({ block(it.sync()) })
    }

    override fun <T> useAsyncCommands(block: (RedisAsyncCommands<String, String>) -> T): CompletableFuture<T?> {
        return useAsyncConnection({ block(it.async()) })
    }

    override fun <T> useReactiveCommands(block: (RedisReactiveCommands<String, String>) -> T): CompletableFuture<T?> {
        return useAsyncConnection({ block(it.reactive()) })
    }

    override fun <T> usePubSubCommands(block: (RedisPubSubCommands<String, String>) -> T): T? {
        return pubSubConnection?.let { block(it.sync()) }
    }

    override fun <T> usePubSubAsyncCommands(block: (RedisPubSubAsyncCommands<String, String>) -> T): T? {
        return pubSubConnection?.let { block(it.async()) }
    }

    override fun <T> usePubSubReactiveCommands(block: (RedisPubSubReactiveCommands<String, String>) -> T): T? {
        return pubSubConnection?.let { block(it.reactive()) }
    }

    override fun <T> useConnection(
        use: ((StatefulRedisConnection<String, String>) -> T)?,
        useCluster: ((StatefulRedisClusterConnection<String, String>) -> T)?
    ): T? {
        if (use == null || stopped.get()) return null
        return if (enabledSlaves) {
            val targetPool = masterReplicaPool ?: return null
            val connection = try {
                targetPool.borrowObject()
            } catch (e: Exception) {
                warning(
                    """
                        获取连接失败 原因：${e.message}。
                        Failed to borrow connection: ${e.message}.
                    """.t()
                )
                return null
            }

            try {
                use(connection)
            } catch (e: Exception) {
                warning(
                    """
                        Redis 操作失败 原因：${e.message}。
                        Redis operation failed: ${e.message}.
                    """.t()
                )
                null
            } finally {
                targetPool.returnObject(connection)
            }
        } else {
            val targetPool = pool ?: return null
            val connection = try {
                targetPool.borrowObject()
            } catch (e: Exception) {
                warning(
                    """
                        获取连接失败 原因：${e.message}。
                        Failed to borrow connection: ${e.message}.
                    """.t()
                )
                return null
            }

            try {
                use(connection)
            } catch (e: Exception) {
                warning(
                    """
                        Redis 操作失败 原因：${e.message}。
                        Redis operation failed: ${e.message}.
                    """.t()
                )
                null
            } finally {
                targetPool.returnObject(connection)
            }
        }
    }

    private fun logWarning(ctx: PluginContext?, message: String) {
        runCatching {
            if (ctx != null && !ctx.isClosed) {
                ScopedContext.runWith(ctx) { warning(message) }
            } else {
                warning(message)
            }
        }
    }

    override fun <T> useAsyncConnection(
        use: ((StatefulRedisConnection<String, String>) -> T)?,
        useCluster: ((StatefulRedisClusterConnection<String, String>) -> T)?
    ): CompletableFuture<T?> {
        if (use == null || stopped.get()) return CompletableFuture.completedFuture(null)
        val ctx = TabooLib.activeContextOrNull()
        return if (enabledSlaves) {
            val targetPool = masterAsyncReplicaPool ?: return CompletableFuture.completedFuture(null)
            try {
                targetPool.acquire().thenApply { obj ->
                    try {
                        if (ctx != null && !ctx.isClosed) {
                            ScopedContext.callWith(ctx) { use(obj) }
                        } else {
                            use(obj)
                        }
                    } catch (e: Throwable) {
                        logWarning(
                            ctx,
                            """
                                Redis 操作失败 原因：${e.message}。
                                Redis operation failed: ${e.message}.
                            """.t()
                        )
                        null
                    } finally {
                        targetPool.release(obj)
                    }
                }.exceptionally { e ->
                    logWarning(
                        ctx,
                        """
                            获取连接失败 原因：${e.message}。
                            Failed to acquire connection: ${e.message}.
                        """.t()
                    )
                    null
                }
            } catch (e: Throwable) {
                logWarning(
                    ctx,
                    """
                        获取连接失败 原因：${e.message}。
                        Failed to acquire connection: ${e.message}.
                    """.t()
                )
                CompletableFuture.completedFuture(null)
            }
        } else {
            val targetPool = asyncPool ?: return CompletableFuture.completedFuture(null)
            try {
                targetPool.acquire().thenApply { obj ->
                    try {
                        if (ctx != null && !ctx.isClosed) {
                            ScopedContext.callWith(ctx) { use(obj) }
                        } else {
                            use(obj)
                        }
                    } catch (e: Throwable) {
                        logWarning(
                            ctx,
                            """
                                Redis 操作失败 原因：${e.message}。
                                Redis operation failed: ${e.message}.
                            """.t()
                        )
                        null
                    } finally {
                        targetPool.release(obj)
                    }
                }.exceptionally { e ->
                    logWarning(
                        ctx,
                        """
                            获取连接失败 原因：${e.message}。
                            Failed to acquire connection: ${e.message}.
                        """.t()
                    )
                    null
                }
            } catch (e: Throwable) {
                logWarning(
                    ctx,
                    """
                        获取连接失败 原因：${e.message}。
                        Failed to acquire connection: ${e.message}.
                    """.t()
                )
                CompletableFuture.completedFuture(null)
            }
        }
    }
}

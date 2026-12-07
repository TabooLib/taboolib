package taboolib.expansion

import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.cluster.ClusterClientOptions
import io.lettuce.core.cluster.ClusterTopologyRefreshOptions
import io.lettuce.core.cluster.RedisClusterClient
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands
import io.lettuce.core.cluster.api.reactive.RedisClusterReactiveCommands
import io.lettuce.core.cluster.api.sync.RedisClusterCommands
import io.lettuce.core.cluster.pubsub.StatefulRedisClusterPubSubConnection
import io.lettuce.core.cluster.pubsub.api.async.RedisClusterPubSubAsyncCommands
import io.lettuce.core.cluster.pubsub.api.reactive.RedisClusterPubSubReactiveCommands
import io.lettuce.core.cluster.pubsub.api.sync.RedisClusterPubSubCommands
import io.lettuce.core.codec.StringCodec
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
import taboolib.expansion.lettuce.cluster.IRedisClusterCommand
import taboolib.expansion.lettuce.cluster.IRedisClusterPubSub
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.toJavaDuration

@Suppress("DuplicatedCode")
class LettuceClusterRedisClient(val redisConfig: LettuceRedisConfig) : IRedisClient, IRedisChannel, IRedisClusterCommand, IRedisClusterPubSub {

    @Volatile
    var client: RedisClusterClient? = null
    @Volatile
    var pool: GenericObjectPool<StatefulRedisClusterConnection<String, String>>? = null
    @Volatile
    var asyncPool: BoundedAsyncPool<StatefulRedisClusterConnection<String, String>>? = null
    @Volatile
    var pubSubConnection: StatefulRedisClusterPubSubConnection<String, String>? = null
    @Volatile
    var resources: DefaultClientResources? = null

    private val stopped = AtomicBoolean(false)

    @OptIn(ExperimentalStdlibApi::class)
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

            val cluster = redisConfig.cluster
            val uris = cluster.nodes.map { it.redisURIBuilder().build() }
            val clientOptions = ClusterClientOptions.builder()

            if (redisConfig.ssl) {
                clientOptions.sslOptions(redisConfig.sslOptions)
            }

            val topologyRefreshOptions = ClusterTopologyRefreshOptions.builder()
                .enablePeriodicRefresh(cluster.enablePeriodicRefresh)
                .refreshTriggersReconnectAttempts(cluster.refreshTriggersReconnectAttempts)
                .dynamicRefreshSources(cluster.dynamicRefreshSources)
                .closeStaleConnections(cluster.closeStaleConnections)

            val configuredTriggers = cluster.enableAdaptiveRefreshTrigger.toSet()
            if (configuredTriggers.isEmpty()) {
                topologyRefreshOptions.disableAllAdaptiveRefreshTriggers()
            } else {
                val triggersToDisable = ClusterTopologyRefreshOptions.RefreshTrigger.values()
                    .filter { it !in configuredTriggers }
                    .toTypedArray()
                if (triggersToDisable.isNotEmpty()) {
                    topologyRefreshOptions.disableAdaptiveRefreshTrigger(*triggersToDisable)
                }
            }

            cluster.adaptiveRefreshTriggersTimeout?.toJavaDuration()?.let { topologyRefreshOptions.adaptiveRefreshTriggersTimeout(it) }
            cluster.refreshPeriod?.toJavaDuration()?.let { topologyRefreshOptions.refreshPeriod(it) }
            clientOptions
                .topologyRefreshOptions(topologyRefreshOptions.build())
                .autoReconnect(redisConfig.autoReconnect)
                .maxRedirects(cluster.maxRedirects)
                .validateClusterNodeMembership(cluster.validateClusterNodeMembership)
                .pingBeforeActivateConnection(redisConfig.pingBeforeActivateConnection)

            val builtResources = resource.build()
            resources = builtResources
            val createdClient = RedisClusterClient.create(builtResources, uris)
            createdClient.setOptions(clientOptions.build())
            client = createdClient
            pubSubConnection = createdClient.connectPubSub()
            if (autoRelease) {
                LettuceRedis.clusterClients += this
            }

            pool = ConnectionPoolSupport.createGenericObjectPool(
                {
                    createdClient.connect().apply {
                        if (redisConfig.enableSlaves) {
                            val slaves = redisConfig.slaves
                            readFrom = slaves.readFrom
                        }
                    }
                },
                redisConfig.pool.clusterPoolConfig()
            )
            AsyncConnectionPoolSupport.createBoundedObjectPoolAsync(
                {
                    createdClient.connectAsync(StringCodec.UTF8).whenComplete { v, _ ->
                        if (v != null && redisConfig.enableSlaves) {
                            val slaves = redisConfig.slaves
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
                    completableFuture.completeExceptionally(CancellationException("LettuceClusterRedisClient stopped during startup"))
                } else {
                    asyncPool = poolObj
                    completableFuture.complete(null)
                }
            }
        } catch (t: Throwable) {
            runCatching { stop() }
            completableFuture.completeExceptionally(t)
        }
        return completableFuture
    }

    @OptIn(ExperimentalStdlibApi::class)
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

            val cluster = redisConfig.cluster
            val uris = cluster.nodes.map { it.redisURIBuilder().build() }
            val clientOptions = ClusterClientOptions.builder()

            if (redisConfig.ssl) {
                clientOptions.sslOptions(redisConfig.sslOptions)
            }

            val topologyRefreshOptions = ClusterTopologyRefreshOptions.builder()
                .enablePeriodicRefresh(cluster.enablePeriodicRefresh)
                .refreshTriggersReconnectAttempts(cluster.refreshTriggersReconnectAttempts)
                .dynamicRefreshSources(cluster.dynamicRefreshSources)
                .closeStaleConnections(cluster.closeStaleConnections)

            val configuredTriggers = cluster.enableAdaptiveRefreshTrigger.toSet()
            if (configuredTriggers.isEmpty()) {
                topologyRefreshOptions.disableAllAdaptiveRefreshTriggers()
            } else {
                val triggersToDisable = ClusterTopologyRefreshOptions.RefreshTrigger.values()
                    .filter { it !in configuredTriggers }
                    .toTypedArray()
                if (triggersToDisable.isNotEmpty()) {
                    topologyRefreshOptions.disableAdaptiveRefreshTrigger(*triggersToDisable)
                }
            }

            cluster.adaptiveRefreshTriggersTimeout?.toJavaDuration()?.let { topologyRefreshOptions.adaptiveRefreshTriggersTimeout(it) }
            cluster.refreshPeriod?.toJavaDuration()?.let { topologyRefreshOptions.refreshPeriod(it) }
            clientOptions
                .topologyRefreshOptions(topologyRefreshOptions.build())
                .autoReconnect(redisConfig.autoReconnect)
                .maxRedirects(cluster.maxRedirects)
                .validateClusterNodeMembership(cluster.validateClusterNodeMembership)
                .pingBeforeActivateConnection(redisConfig.pingBeforeActivateConnection)

            val builtResources = resource.build()
            resources = builtResources
            val createdClient = RedisClusterClient.create(builtResources, uris)
            createdClient.setOptions(clientOptions.build())
            client = createdClient
            pubSubConnection = createdClient.connectPubSub()

            pool = ConnectionPoolSupport.createGenericObjectPool(
                {
                    createdClient.connect().apply {
                        if (redisConfig.enableSlaves) {
                            val slaves = redisConfig.slaves
                            readFrom = slaves.readFrom
                        }
                    }
                },
                redisConfig.pool.clusterPoolConfig()
            )
            asyncPool = AsyncConnectionPoolSupport.createBoundedObjectPool(
                {
                    createdClient.connectAsync(StringCodec.UTF8).whenComplete { v, _ ->
                        if (v != null && redisConfig.enableSlaves) {
                            val slaves = redisConfig.slaves
                            v.readFrom = slaves.readFrom
                        }
                    }
                },
                redisConfig.asyncPool.poolConfig()
            )
            if (autoRelease) {
                LettuceRedis.clusterClients += this
            }
        } catch (t: Throwable) {
            runCatching { stop() }
            throw t
        }
    }

    override fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        runCatching { pubSubConnection?.close() }
        runCatching { asyncPool?.close() }
        runCatching { pool?.close() }
        runCatching { client?.shutdown() }
        runCatching { resources?.shutdown() }
        pubSubConnection = null
        asyncPool = null
        pool = null
        client = null
        resources = null
    }

    override fun <T> useCommands(block: (RedisClusterCommands<String, String>) -> T): T? {
        return useConnection(useCluster = { block(it.sync()) })
    }

    override fun <T> useAsyncCommands(block: (RedisClusterAsyncCommands<String, String>) -> T): CompletableFuture<T?> {
        return useAsyncConnection(useCluster = { block(it.async()) })
    }

    override fun <T> useReactiveCommands(block: (RedisClusterReactiveCommands<String, String>) -> T): CompletableFuture<T?> {
        return useAsyncConnection(useCluster = { block(it.reactive()) })
    }

    override fun <T> useClusterPubSubCommands(block: (RedisClusterPubSubCommands<String, String>) -> T): T? {
        return pubSubConnection?.let { block(it.sync()) }
    }

    override fun <T> useClusterPubSubAsyncCommands(block: (RedisClusterPubSubAsyncCommands<String, String>) -> T): T? {
        return pubSubConnection?.let { block(it.async()) }
    }

    override fun <T> useClusterPubSubReactiveCommands(block: (RedisClusterPubSubReactiveCommands<String, String>) -> T): T? {
        return pubSubConnection?.let { block(it.reactive()) }
    }

    override fun <T> useConnection(
        use: ((StatefulRedisConnection<String, String>) -> T)?,
        useCluster: ((StatefulRedisClusterConnection<String, String>) -> T)?
    ): T? {
        if (useCluster == null || stopped.get()) return null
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

        return try {
            useCluster(connection)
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
        if (useCluster == null || stopped.get()) return CompletableFuture.completedFuture(null)
        val targetPool = asyncPool ?: return CompletableFuture.completedFuture(null)
        val ctx = TabooLib.activeContextOrNull()
        return try {
            targetPool.acquire().thenApply { connection ->
                try {
                    if (ctx != null && !ctx.isClosed) {
                        ScopedContext.callWith(ctx) { useCluster(connection) }
                    } else {
                        useCluster(connection)
                    }
                } catch (e: Exception) {
                    logWarning(
                        ctx,
                        """
                            Redis 操作失败 原因：${e.message}。
                            Redis operation failed: ${e.message}.
                        """.t()
                    )
                    null
                } finally {
                    targetPool.release(connection)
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
        } catch (e: Exception) {
            logWarning(
                ctx,
                """
                    获取连接失败 原因：${e.message}。
                    Failed to borrow connection: ${e.message}.
                """.t()
            )
            CompletableFuture.completedFuture(null)
        }
    }
}

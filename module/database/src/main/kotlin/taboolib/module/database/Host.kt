package taboolib.module.database

import com.zaxxer.hikari.HikariDataSource
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * 数据库地址
 *
 * @author sky
 * @since 2018-05-14 19:07
 */
abstract class Host<T : ColumnBuilder> {

    abstract val columnBuilder: ColumnBuilder

    abstract val connectionUrl: String?

    abstract val connectionUrlSimple: String?

    abstract val driverClass: String

    @Suppress("NOTHING_TO_INLINE")
    inline fun createDataSource(autoRelease: Boolean = true, withoutConfig: Boolean = false): DataSource {
        return createDataSource(
            autoRelease,
            withoutConfig,
            if (autoRelease) TabooLib.callerContext() else null
        )
    }

    fun createDataSource(autoRelease: Boolean, withoutConfig: Boolean, ctx: PluginContext?): DataSource {
        val dataSource = if (withoutConfig) Database.createDataSourceWithoutConfig(this) else Database.createDataSource(this)
        if (autoRelease && ctx != null) {
            val state = stateOf(ctx)
            val hikari = dataSource as HikariDataSource
            if (state.released.get() || ctx.isClosed) {
                runCatching { hikari.close() }
                error("PluginContext '${ctx.pluginId}' is already closed")
            }
            state.dataSources += hikari
            if (state.released.get() || ctx.isClosed) {
                state.dataSources.remove(hikari)
                runCatching { hikari.close() }
                error("PluginContext '${ctx.pluginId}' is already closed")
            }
        }
        return dataSource
    }

    internal companion object {

        private class State {
            val dataSources = CopyOnWriteArrayList<HikariDataSource>()
            val callbackClose = CopyOnWriteArrayList<Runnable>()
            val released = AtomicBoolean(false)
        }

        private val STATE_KEY = ContextKey.of<State>("Database.Host.state")

        private fun stateOf(ctx: PluginContext): State {
            return ctx.getOrPut(STATE_KEY) {
                State().also { state ->
                    ctx.registerCloseableOnce(STATE_KEY, AutoCloseable { releaseState(state) })
                }
            }
        }

        internal fun registerCloseCallback(func: Runnable) {
            val ctx = TabooLib.activeContext()
            val state = stateOf(ctx)
            if (state.released.get() || ctx.isClosed) {
                runCatching { func.run() }
                return
            }
            state.callbackClose += func
        }

        internal val dataSources: CopyOnWriteArrayList<HikariDataSource>
            get() = stateOf(TabooLib.activeContext()).dataSources

        internal val callbackClose: CopyOnWriteArrayList<Runnable>
            get() = stateOf(TabooLib.activeContext()).callbackClose

        private fun releaseState(state: State) {
            if (!state.released.compareAndSet(false, true)) {
                return
            }
            state.callbackClose.forEach { runCatching { it.run() } }
            state.dataSources.forEach { runCatching { it.close() } }
            state.callbackClose.clear()
            state.dataSources.clear()
        }

        @Awake(LifeCycle.DISABLE)
        internal fun release() {
            val ctx = TabooLib.activeContextOrNull() ?: return
            ctx.get(STATE_KEY)?.let { releaseState(it) }
        }
    }
}

package taboolib.expansion.ioc.persistence

import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.expansion.DataMapper
import taboolib.expansion.PersistentContainer
import taboolib.expansion.db
import taboolib.expansion.mapper.DataMapperImpl
import taboolib.expansion.persistentContainer
import java.util.concurrent.ConcurrentHashMap

/**
 * ptc-object 桥接层。
 *
 * 管理数据类的持久化容器和 DataMapper 实例。
 */
object PersistenceManager {

    private class State {
        val dataClasses: MutableSet<Class<*>> = ConcurrentHashMap.newKeySet()
        var container: PersistentContainer? = null
        val mappers = ConcurrentHashMap<Class<*>, DataMapper<*>>()
    }

    private val STATE_KEY = ContextKey.of<State>("IoC.PersistenceManager.state")

    private fun currentState(): State {
        return TabooLib.activeContext().getOrPut(STATE_KEY) { State() }
    }

    /** 待注册的数据类 */
    val dataClasses: MutableSet<Class<*>>
        get() = currentState().dataClasses

    /** 共享容器实例 */
    var container: PersistentContainer?
        get() = currentState().container
        private set(value) { currentState().container = value }

    /** 类型 → Mapper 映射 */
    val mappers: ConcurrentHashMap<Class<*>, DataMapper<*>>
        get() = currentState().mappers

    /**
     * 初始化持久化层（失败时快速失败抛出异常，并清理已创建容器）。
     */
    fun initialize() {
        val state = currentState()
        if (state.dataClasses.isEmpty()) return
        val created = persistentContainer(db()) {
            for (clazz in state.dataClasses) {
                new(clazz)
            }
        }
        try {
            state.container = created
            for (clazz in state.dataClasses) {
                state.mappers[clazz] = DataMapperImpl(clazz, created, null)
            }
        } catch (t: Throwable) {
            state.mappers.clear()
            state.container = null
            runCatching { created.close() }
            throw t
        }
    }

    /**
     * 获取指定类型的 DataMapper。
     */
    @Suppress("UNCHECKED_CAST")
    fun <T> getMapper(type: Class<T>): DataMapper<T>? {
        return mappers[type] as? DataMapper<T>
    }

    /**
     * 关闭持久化层。
     */
    fun shutdown() {
        val ctx = TabooLib.activeContextOrNull() ?: return
        val state = ctx.get(STATE_KEY) ?: return
        runCatching { state.container?.close() }
        state.container = null
        state.mappers.clear()
        state.dataClasses.clear()
    }
}

package taboolib.module.configuration

import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.io.newFile
import taboolib.common.platform.Awake
import taboolib.common.platform.function.getDataFolder
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private class LocalDataState {

    val files = ConcurrentHashMap<String, Configuration>()
    val started = AtomicBoolean(false)

    @Volatile
    var task: PlatformExecutor.PlatformTask? = null

    @Volatile
    var dataFolder: File? = null
}

private val STATE_KEY = ContextKey.of<LocalDataState>("LocalData.state")

private fun stateFor(ctx: PluginContext): LocalDataState {
    return ctx.getOrPut(STATE_KEY) {
        val state = LocalDataState()
        ctx.registerCloseableOnce(STATE_KEY, AutoCloseable {
            state.task?.cancel()
            state.task = null
            saveState(state, ctx)
            state.files.clear()
        })
        state
    }
}

private fun saveState(state: LocalDataState, ctx: PluginContext) {
    if (state.files.isEmpty()) {
        return
    }
    val folder = state.dataFolder ?: ctx.dataFolder ?: return
    state.files.forEach { (path, conf) ->
        conf.saveToFile(File(folder, path))
    }
}

/**
 * 创建一个临时的本地数据文件
 *
 * @param path 文件路径
 * @param saveTime 自动保存时间
 * @param type 文件类型
 * @return [Configuration]
 */
@Suppress("NOTHING_TO_INLINE")
inline fun createTempData(path: String, saveTime: Long = 1200, type: Type? = null): Configuration {
    return createTempData(path, saveTime, type, TabooLib.callerContext())
}

fun createTempData(path: String, saveTime: Long, type: Type?, ctx: PluginContext): Configuration {
    val state = stateFor(ctx)
    val folder = state.dataFolder ?: getDataFolder(ctx).also { state.dataFolder = it }
    state.files[path]?.let { return it }
    if (state.started.compareAndSet(false, true)) {
        val scheduled = submit(async = true, period = saveTime, executor = {
            saveState(state, ctx)
        }, ctx = ctx)
        state.task = scheduled
        if (ctx.isClosed) {
            scheduled.cancel()
        }
    }
    return state.files.computeIfAbsent(path) {
        Configuration.loadFromFile(newFile(folder, path, create = true), type)
    }
}

@Deprecated("Use createTempData instead.", ReplaceWith("createTempData(path, saveTime, type)"))
@Suppress("NOTHING_TO_INLINE")
inline fun createLocal(path: String, saveTime: Long = 1200, type: Type? = null): Configuration {
    return createTempData(path, saveTime, type, TabooLib.callerContext())
}

object LocalData {

    @Awake(LifeCycle.DISABLE)
    fun saveAll() {
        val ctx = TabooLib.activeContextOrNull() ?: return
        val state = ctx.get(STATE_KEY) ?: return
        saveState(state, ctx)
    }
}

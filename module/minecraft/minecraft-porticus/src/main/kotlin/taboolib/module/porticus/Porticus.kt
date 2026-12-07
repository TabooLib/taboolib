package taboolib.module.porticus

import net.md_5.bungee.BungeeCord
import org.bukkit.Bukkit
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Porticus API 通用入口（共享运行时按 {@link PluginContext} 隔离每个插件的通道与通讯任务）。
 *
 * @author 坏黑
 * @since 2020-10-15
 */
@PlatformSide(Platform.BUKKIT, Platform.BUNGEE)
object Porticus {

    private class State(val channelId: String) {
        val missions = CopyOnWriteArrayList<PorticusMission>()
        @Volatile
        var api: API? = null
    }

    private val STATE_KEY = ContextKey.of<State>("Porticus.state")
    private val bungeeChannelRefs = ConcurrentHashMap<String, AtomicInteger>()

    private fun buildChannelId(pluginId: String): String {
        val lower = pluginId.lowercase()
        val sanitized = lower.replace(Regex("[^a-z0-9_.-]"), "_").ifEmpty { "plugin" }
        val slug = if (sanitized.length <= 10 && sanitized == lower) {
            sanitized
        } else {
            val h = lower.hashCode()
            val mixed = ((h ushr 16) xor h) and 0xFFFF
            val hash = mixed.toString(16).padStart(4, '0')
            "${sanitized.take(6)}$hash"
        }
        return "t_$slug:main"
    }

    private fun stateFor(ctx: PluginContext): State {
        return ctx.getOrPut(STATE_KEY) {
            State(buildChannelId(ctx.pluginId))
        }
    }

    @JvmStatic
    fun channelIdFor(ctx: PluginContext): String = stateFor(ctx).channelId

    @JvmStatic
    fun missionsFor(ctx: PluginContext): CopyOnWriteArrayList<PorticusMission> = stateFor(ctx).missions

    @JvmStatic
    fun apiFor(ctx: PluginContext): API? = stateFor(ctx).api

    @JvmStatic
    fun acquireBungeeChannel(channelId: String): Boolean {
        var first = false
        bungeeChannelRefs.compute(channelId) { _, count ->
            val counter = count ?: AtomicInteger(0)
            first = counter.incrementAndGet() == 1
            counter
        }
        return first
    }

    @JvmStatic
    fun releaseBungeeChannel(channelId: String): Boolean {
        var shouldUnregister = false
        bungeeChannelRefs.computeIfPresent(channelId) { _, count ->
            if (count.decrementAndGet() <= 0) {
                shouldUnregister = true
                null
            } else {
                count
            }
        }
        return shouldUnregister
    }

    val channelId: String
        get() = stateFor(TabooLib.activeContext()).channelId

    /**
     * 获取正在运行的通讯任务
     */
    val missions: CopyOnWriteArrayList<PorticusMission>
        get() = stateFor(TabooLib.activeContext()).missions

    /**
     * 获取 Porticus API
     */
    @JvmStatic
    val API: API
        get() = stateFor(TabooLib.activeContext()).api
            ?: error("Porticus API is not initialized for plugin '${TabooLib.activeContext().pluginId}'")

    /**
     * 因需要注册监听器，该方法不能在 onEnable 之前运行
     */
    @Awake(LifeCycle.ENABLE)
    private fun onEnable() {
        val ctx = TabooLib.activeContext()
        val state = stateFor(ctx)
        try {
            Bukkit.getServer()
            state.api = taboolib.module.porticus.bukkitside.PorticusAPI(ctx)
            return
        } catch (ignored: Throwable) {
        }
        try {
            BungeeCord.getInstance()
            state.api = taboolib.module.porticus.bungeeside.PorticusAPI(ctx)
        } catch (ignored: Throwable) {
        }
    }
}

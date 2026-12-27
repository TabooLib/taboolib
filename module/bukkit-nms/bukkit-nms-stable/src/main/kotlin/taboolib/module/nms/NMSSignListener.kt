package taboolib.module.nms

import org.bukkit.event.player.PlayerQuitEvent
import taboolib.common.TabooLib
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.submit
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.platform.BukkitPlatform
import taboolib.platform.Folia
import taboolib.platform.FoliaExecutor
import java.util.concurrent.ConcurrentHashMap

// region NMSSignListener
/**
 * 接收牌子更新包并完成输入回调（Owner Capture：每个回调捕获注册插件上下文并随插件卸载自动清理）。
 *
 * @author sky
 */
@KernelScoped
@PlatformSide(Platform.BUKKIT)
internal object NMSSignListener {

    private class CallbackEntry(val owner: PluginContext?, val func: (Array<String>) -> Unit)

    private val CLEANUP_KEY = ContextKey.of<Boolean>("NMSSignListener.cleanup")

    private val ownedCallbacks = ConcurrentHashMap<String, CallbackEntry>()

    /**
     * 兼容回调视图（已废弃，请使用 {@link #registerCallback}）。
     */
    @Deprecated("Use registerCallback instead")
    val callback = ConcurrentHashMap<String, (Array<String>) -> Unit>()

    fun registerCallback(playerName: String, func: (Array<String>) -> Unit) {
        val owner = ScopedContext.currentOrNull()
        if (owner != null && owner.isClosed) {
            return
        }
        val entry = CallbackEntry(owner, func)
        ownedCallbacks[playerName] = entry
        callback.remove(playerName)
        if (owner != null && owner.putIfAbsent(CLEANUP_KEY, java.lang.Boolean.TRUE) == null) {
            owner.registerCloseableOnce(CLEANUP_KEY, AutoCloseable {
                ownedCallbacks.entries.removeIf { it.value.owner === owner }
            })
        }
        if (owner != null && owner.isClosed) {
            ownedCallbacks.remove(playerName, entry)
        }
    }

    /**
     * 玩家离开时清理尚未完成的输入回调。
     */
    @SubscribeEvent
    fun onQuit(event: PlayerQuitEvent) {
        ownedCallbacks.remove(event.player.name)
        callback.remove(event.player.name)
    }

    /**
     * 处理玩家提交的牌子文本，每个回调只会消费一次。
     */
    @SubscribeEvent
    fun onReceive(event: PacketReceiveEvent) {
        if (event.packet.name == "PacketPlayInUpdateSign" || event.packet.name == "ServerboundSignUpdatePacket") {
            val owned = ownedCallbacks.remove(event.player.name)
            val legacyFunc = if (owned == null) callback.remove(event.player.name) else null
            val ownerCtx = if (owned != null) owned.owner else ScopedContext.currentOrNull()
            val function = owned?.func ?: legacyFunc ?: return
            if (ownerCtx != null && ownerCtx.isClosed) {
                return
            }
            val lines = when {
                MinecraftVersion.isHigherOrEqual(MinecraftVersion.V26_3) -> event.packet.read<List<String>>("lines")!!.toTypedArray()
                MinecraftVersion.isHigherOrEqual(MinecraftVersion.V1_17) -> event.packet.read<Array<String>>("lines")!!
                MinecraftVersion.isHigherOrEqual(MinecraftVersion.V1_9) -> event.packet.read<Array<String>>("b")!!
                else -> event.packet.read<Array<Any>>("b")!!.map { NMSSign.instance.deserialize(it) }.toTypedArray()
            }
            if (Folia.isFolia) {
                val host = if (ownerCtx != null) BukkitPlatform.getNativePlugin(ownerCtx) else BukkitPlatform.getNativePlugin()
                FoliaExecutor.REGION_SCHEDULER.run(host, event.player.location) {
                    if (ownerCtx != null) {
                        if (!ownerCtx.isClosed) ScopedContext.runWith(ownerCtx) { function.invoke(lines) }
                    } else {
                        function.invoke(lines)
                    }
                }
            } else if (ownerCtx != null) {
                ScopedContext.runWith(ownerCtx) {
                    submit {
                        if (!ownerCtx.isClosed) {
                            ScopedContext.runWith(ownerCtx) { function.invoke(lines) }
                        }
                    }
                }
            } else {
                submit { function.invoke(lines) }
            }
        }
    }
}
// endregion

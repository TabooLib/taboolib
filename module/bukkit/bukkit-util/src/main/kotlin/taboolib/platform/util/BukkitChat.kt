package taboolib.platform.util

import org.bukkit.entity.Player
import org.bukkit.event.player.AsyncPlayerChatEvent
import org.bukkit.event.player.PlayerQuitEvent
import taboolib.common.TabooLib
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 捕获玩家输入的消息
 */
fun Player.nextChat(function: (message: String) -> Unit) {
    val ownerCtx = TabooLib.activeContextOrNull()
    if (ownerCtx != null && ownerCtx.isClosed) return
    ChatListener.inputs[name] = ChatListener.createEntry(ownerCtx, function)
}

/**
 * 捕获玩家输入的消息
 */
fun Player.nextChat(function: (message: String) -> Unit, reuse: (player: Player) -> Unit = {}) {
    val ownerCtx = TabooLib.activeContextOrNull()
    if (ownerCtx != null && ownerCtx.isClosed) return
    val entry = ChatListener.createEntry(ownerCtx, function)
    while (true) {
        val existing = ChatListener.inputs.putIfAbsent(name, entry) ?: return
        if (existing.owner?.isClosed == true) {
            ChatListener.inputs.remove(name, existing)
            continue
        }
        reuse(this)
        return
    }
}

/**
 * 捕获玩家输入的消息（在一定时间内）
 */
fun Player.nextChatInTick(tick: Long, func: (message: String) -> Unit, timeout: (player: Player) -> Unit = {}, reuse: (player: Player) -> Unit = {}) {
    val ownerCtx = TabooLib.activeContextOrNull()
    if (ownerCtx != null && ownerCtx.isClosed) return
    val entry = ChatListener.createEntry(ownerCtx, func)
    while (true) {
        val existing = ChatListener.inputs.putIfAbsent(name, entry) ?: break
        if (existing.owner?.isClosed == true) {
            ChatListener.inputs.remove(name, existing)
            continue
        }
        reuse(this)
        return
    }
    val task: PlatformExecutor.PlatformTask.() -> Unit = {
        if (ChatListener.inputs.remove(name, entry)) {
            if (ownerCtx == null || !ownerCtx.isClosed) {
                ChatListener.runWithOwner(ownerCtx) { timeout(this@nextChatInTick) }
            }
        }
    }
    if (ownerCtx != null) {
        submit(delay = tick, executor = task, ctx = ownerCtx)
    } else {
        submit(delay = tick, executor = task)
    }
}

fun Player.cancelNextChat(execute: Boolean = true) {
    val entry = ChatListener.inputs.remove(name) ?: return
    val owner = entry.owner
    if (execute && (owner == null || !owner.isClosed)) {
        ChatListener.runWithOwner(owner) { entry.callback("") }
    }
}

@KernelScoped
@PlatformSide(Platform.BUKKIT)
internal object ChatListener {

    class ChatEntry(val owner: PluginContext?, val callback: (String) -> Unit)

    private val CLEANUP_KEY = ContextKey.of<Boolean>("BukkitChat.cleanup")

    val inputs = ConcurrentHashMap<String, ChatEntry>()

    fun createEntry(ownerCtx: PluginContext?, callback: (String) -> Unit): ChatEntry {
        if (ownerCtx != null && !ownerCtx.isClosed && ownerCtx.putIfAbsent(CLEANUP_KEY, java.lang.Boolean.TRUE) == null) {
            ownerCtx.registerCloseableOnce(CLEANUP_KEY, AutoCloseable {
                inputs.entries.removeIf { it.value.owner === ownerCtx }
            })
        }
        return ChatEntry(ownerCtx, callback)
    }

    inline fun runWithOwner(owner: PluginContext?, crossinline block: () -> Unit) {
        if (owner != null) {
            ScopedContext.runWith(owner) { block() }
        } else {
            block()
        }
    }

    @SubscribeEvent
    fun e(e: PlayerQuitEvent) {
        inputs.remove(e.player.name)
    }

    @SubscribeEvent
    fun e(e: AsyncPlayerChatEvent) {
        val entry = inputs.remove(e.player.name) ?: return
        val owner = entry.owner
        if (owner != null && owner.isClosed) {
            return
        }
        runWithOwner(owner) { entry.callback(e.message) }
        e.isCancelled = true
    }
}

package taboolib.platform.util

import net.md_5.bungee.api.chat.TextComponent
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerEditBookEvent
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
import taboolib.library.xseries.XMaterial
import java.util.concurrent.ConcurrentHashMap

/**
 * 向玩家发送一本书
 * 并捕获该书本的编辑动作
 *
 * @param display    展示名称
 * @param disposable 编辑后销毁
 * @param content     原始内容
 * @param catcher    编辑动作
 */
fun Player.inputBook(display: String, disposable: Boolean = true, content: List<String> = emptyList(), catcher: (List<String>) -> Unit) {
    val ownerCtx = TabooLib.activeContextOrNull()
    if (ownerCtx != null && ownerCtx.isClosed) return
    // 移除正在编辑的书本
    inventory.takeItem(99) { i -> i.hasLore(BookListener.regex[0]) }
    // 发送书本
    giveItem(
        buildBook {
            write(content.joinToString("\n"))
            setMaterial(XMaterial.WRITABLE_BOOK)
            name = "§f$display"
            lore += BookListener.regex[0]
            lore += if (disposable) {
                BookListener.regex[1]
            } else {
                BookListener.regex[2]
            }
        }
    )
    BookListener.inputs[name] = BookListener.createEntry(ownerCtx, catcher)
}

@KernelScoped
@PlatformSide(Platform.BUKKIT)
internal object BookListener {

    class BookEntry(val owner: PluginContext?, val callback: (List<String>) -> Unit)

    private val CLEANUP_KEY = ContextKey.of<Boolean>("BukkitBook.cleanup")

    internal val regex = arrayOf("§7Right-Click to open and write.", "§cDisposable", "§aReusable")

    internal val inputs = ConcurrentHashMap<String, BookEntry>()

    fun createEntry(ownerCtx: PluginContext?, callback: (List<String>) -> Unit): BookEntry {
        if (ownerCtx != null && !ownerCtx.isClosed && ownerCtx.putIfAbsent(CLEANUP_KEY, java.lang.Boolean.TRUE) == null) {
            ownerCtx.registerCloseableOnce(CLEANUP_KEY, AutoCloseable {
                inputs.entries.removeIf { it.value.owner === ownerCtx }
            })
        }
        return BookEntry(ownerCtx, callback)
    }

    @SubscribeEvent
    fun onQuit(event: PlayerQuitEvent) {
        inputs.remove(event.player.name)
    }

    @SubscribeEvent
    fun onPlayerEditBookEvent(event: PlayerEditBookEvent) {
        val lore = event.newBookMeta.lore
        if (lore != null && lore.getOrNull(0) == regex[0]) {
            val entry = inputs[event.player.name] ?: return
            val owner = entry.owner
            if (owner != null && owner.isClosed) {
                inputs.remove(event.player.name, entry)
                return
            }
            val pages = event.newBookMeta.pages.flatMap { TextComponent(it).toPlainText().replace("§0", "").split("\n") }
            if (owner != null) {
                ScopedContext.runWith(owner) { entry.callback(pages) }
            } else {
                entry.callback(pages)
            }
            if (lore.getOrNull(1) == regex[1]) {
                inputs.remove(event.player.name, entry)
                if (owner != null && !owner.isClosed) {
                    submit(delay = 1, executor = {
                        event.player.inventory.takeItem(99) { i -> i.hasLore(regex[0]) }
                    }, ctx = owner)
                } else if (owner == null) {
                    submit(delay = 1) {
                        event.player.inventory.takeItem(99) { i -> i.hasLore(regex[0]) }
                    }
                }
            }
        }
    }
}

package taboolib.module.ui

import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerItemHeldEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.platform.Ghost
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.submit
import taboolib.common.platform.function.submitAsync
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.module.ui.type.impl.ChestImpl
import taboolib.platform.util.isNotAir
import taboolib.platform.util.setMeta

@KernelScoped
@PlatformSide(Platform.BUKKIT)
internal object ClickListener {

    @Awake(LifeCycle.DISABLE)
    fun onDisable() {
        closeMenusForContext(TabooLib.activeContextOrNull())
    }

    internal fun closeMenusForContext(ctx: PluginContext?) {
        val onlinePlayers: Collection<Player>? = try {
            Bukkit.getOnlinePlayers()
        } catch (_: Throwable) {
            null
        }
        onlinePlayers?.forEach {
            val openInv: org.bukkit.inventory.InventoryView? = it.openInventory
            if (openInv != null) {
                val holder = MenuHolder.holderFromInventory(InventoryViewProxy.getTopInventory(openInv))
                if (holder != null && (ctx == null || holder.ownerContext === ctx)) {
                    it.closeInventory()
                }
            }
        }
    }

    private inline fun withOwner(ctx: PluginContext?, crossinline block: () -> Unit) {
        if (ctx != null) {
            if (ctx.isClosed) return
            ScopedContext.runWith(ctx) { block() }
        } else {
            block()
        }
    }

    @SubscribeEvent
    fun onOpen(e: InventoryOpenEvent) {
        val holder = MenuHolder.holderFromInventory(e.inventory) ?: return
        val builder = holder.menu as? ChestImpl ?: return
        val ownerCtx = holder.ownerContext
        if (ownerCtx != null && ownerCtx.isClosed) return
        val player = e.player as Player
        // 构建回调
        if (ownerCtx != null) {
            submit(executor = {
                if (!ownerCtx.isClosed) {
                    ScopedContext.runWith(ownerCtx) {
                        builder.buildCallback(player, e.inventory)
                        builder.finalBuildCallback(player, e.inventory)
                    }
                }
            }, ctx = ownerCtx)
            submitAsync(executor = {
                if (!ownerCtx.isClosed) {
                    ScopedContext.runWith(ownerCtx) {
                        builder.asyncBuildCallback(player, e.inventory)
                        builder.asyncFinalBuildCallback(player, e.inventory)
                    }
                }
            }, ctx = ownerCtx)
        } else {
            submit {
                builder.buildCallback(player, e.inventory)
                builder.finalBuildCallback(player, e.inventory)
            }
            submitAsync {
                builder.asyncBuildCallback(player, e.inventory)
                builder.asyncFinalBuildCallback(player, e.inventory)
            }
        }
    }

    @SubscribeEvent
    @Suppress("DuplicatedCode")
    fun onClick(e: InventoryClickEvent) {
        val holder = MenuHolder.holderFromInventory(e.inventory) ?: return
        val builder = holder.menu as? ChestImpl ?: return
        val ownerCtx = holder.ownerContext
        if (ownerCtx != null && ownerCtx.isClosed) {
            e.isCancelled = true
            return
        }
        withOwner(ownerCtx) {
            // 锁定主手
            if (builder.handLocked) {
                if (e.action == InventoryAction.COLLECT_TO_CURSOR) {
                    if (e.cursor?.isSimilar(e.inventory.getItem(e.whoClicked.inventory.heldItemSlot)) == true) {
                        e.isCancelled = true
                    }
                } else if (e.rawSlot - e.inventory.size - 27 == e.whoClicked.inventory.heldItemSlot || e.click == org.bukkit.event.inventory.ClickType.NUMBER_KEY && e.hotbarButton == e.whoClicked.inventory.heldItemSlot) {
                    e.isCancelled = true
                }
            }
            // 处理事件
            try {
                val event = ClickEvent(e, ClickType.CLICK, builder.getSlot(e.rawSlot), builder)
                builder.clickCallback.forEach { it(event) }
                builder.selfClickCallback(event)
            } catch (t: Throwable) {
                t.printStackTrace()
            }
            // 如果事件取消则不处理后续逻辑
            if (e.isCancelled) {
                return@withOwner
            }
            // 丢弃逻辑
            if (e.currentItem.isNotAir() && e.click == org.bukkit.event.inventory.ClickType.DROP) {
                val item = VectorUtil.itemDrop(e.whoClicked as Player, e.currentItem)
                item.pickupDelay = 20
                item.setMeta("internal-drop", true)
                val event = PlayerDropItemEvent((e.whoClicked as Player), item)
                Bukkit.getPluginManager().callEvent(event)
                if (event.isCancelled) {
                    event.itemDrop.remove()
                } else {
                    e.currentItem?.type = Material.AIR
                    e.currentItem = null
                }
            } else if (e.cursor.isNotAir() && e.rawSlot == -999) {
                val item = VectorUtil.itemDrop(e.whoClicked as Player, e.cursor)
                item.pickupDelay = 20
                item.setMeta("internal-drop", true)
                val event = PlayerDropItemEvent((e.whoClicked as Player), item)
                Bukkit.getPluginManager().callEvent(event)
                if (event.isCancelled) {
                    event.itemDrop.remove()
                } else {
                    InventoryViewProxy.getCursor(e.view)?.type = Material.AIR
                    InventoryViewProxy.setCursor(e.view, null)
                }
            }
        }
    }

    @SubscribeEvent
    fun onDrag(e: InventoryDragEvent) {
        val holder = MenuHolder.holderFromInventory(e.inventory) ?: return
        val menu = holder.menu as? ChestImpl ?: return
        val ownerCtx = holder.ownerContext
        if (ownerCtx != null && ownerCtx.isClosed) {
            e.isCancelled = true
            return
        }
        withOwner(ownerCtx) {
            val clickEvent = ClickEvent(e, ClickType.DRAG, ' ', menu)
            menu.clickCallback.forEach { it.invoke(clickEvent) }
            menu.selfClickCallback(clickEvent)
        }
    }

    @SubscribeEvent
    fun onClose(e: InventoryCloseEvent) {
        val holder = MenuHolder.holderFromInventory(e.inventory) ?: return
        val menu = holder.menu as? ChestImpl ?: return
        withOwner(holder.ownerContext) {
            // 标题更新 && 跳过关闭回调
            if (menu.isUpdateTitle && menu.isSkipCloseCallbackOnUpdateTitle) {
                return@withOwner
            }
            menu.closeCallback.invoke(e)
            // 只触发一次
            if (menu.onceCloseCallback) {
                menu.closeCallback = {}
            }
        }
    }

    @SubscribeEvent
    fun onDropItem(e: PlayerDropItemEvent) {
        val openInv: org.bukkit.inventory.InventoryView? = e.player.openInventory
        if (openInv == null) return
        val holder = MenuHolder.holderFromInventory(InventoryViewProxy.getTopInventory(openInv)) ?: return
        if (holder.ownerContext?.isClosed == true) return
        if (holder.menu.handLocked && !e.itemDrop.hasMetadata("internal-drop")) {
            e.isCancelled = true
        }
    }

    @SubscribeEvent
    fun onItemHeld(e: PlayerItemHeldEvent) {
        val openInv: org.bukkit.inventory.InventoryView? = e.player.openInventory
        if (openInv == null) return
        val holder = MenuHolder.holderFromInventory(InventoryViewProxy.getTopInventory(openInv)) ?: return
        if (holder.ownerContext?.isClosed == true) return
        if (holder.menu.handLocked) {
            e.isCancelled = true
        }
    }

    @Ghost
    @SubscribeEvent
    fun onSwap(e: PlayerSwapHandItemsEvent) {
        val openInv: org.bukkit.inventory.InventoryView? = e.player.openInventory
        if (openInv == null) return
        val holder = MenuHolder.holderFromInventory(InventoryViewProxy.getTopInventory(openInv)) ?: return
        if (holder.ownerContext?.isClosed == true) return
        if (holder.menu.handLocked) {
            e.isCancelled = true
        }
    }
}

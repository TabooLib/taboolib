package taboolib.module.ui.virtual

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.ItemStack
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.platform.Ghost
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.unsafeLazy
import taboolib.module.nms.MinecraftVersion
import taboolib.module.nms.PacketReceiveEvent
import taboolib.module.nms.nmsProxy
import taboolib.module.ui.InventoryViewProxy
import taboolib.module.ui.MenuHolder
import taboolib.module.ui.type.AnvilCallback
import java.util.concurrent.ConcurrentHashMap

/**
 * TabooLib
 * taboolib.module.ui.virtual.InventoryHandler
 *
 * @author 坏黑
 * @since 2023/1/15 21:27
 */
abstract class InventoryHandler {

    abstract fun craftChatMessageToPlain(message: Any): String

    abstract fun parseToCraftChatMessage(source: String): Any

    abstract fun openInventory(player: Player, inventory: VirtualInventory, cursorItem: ItemStack = player.itemOnCursor, updateId: Boolean = true): RemoteInventory

    @KernelScoped
    @PlatformSide(Platform.BUKKIT)
    companion object {

        val instance by unsafeLazy { nmsProxy<InventoryHandler>() }

        val playerContainerCounterMap = ConcurrentHashMap<String, Int>()

        val playerRemoteInventoryMap = ConcurrentHashMap<String, RemoteInventory>()

        val playerRemoteInventoryOwnerMap = ConcurrentHashMap<String, PluginContext>()

        private val CLEANUP_KEY = ContextKey.of<Boolean>("InventoryHandler.cleanup")

        internal fun bindOwner(playerName: String, ownerCtx: PluginContext?) {
            if (ownerCtx != null) {
                if (ownerCtx.isClosed) {
                    playerRemoteInventoryOwnerMap.remove(playerName)
                    return
                }
                playerRemoteInventoryOwnerMap[playerName] = ownerCtx
                if (ownerCtx.putIfAbsent(CLEANUP_KEY, java.lang.Boolean.TRUE) == null) {
                    ownerCtx.registerCloseableOnce(CLEANUP_KEY, AutoCloseable {
                        cleanupOwner(ownerCtx)
                    })
                }
            } else {
                playerRemoteInventoryOwnerMap.remove(playerName)
            }
        }

        internal fun cleanupOwner(ownerCtx: PluginContext) {
            val iterator = playerRemoteInventoryOwnerMap.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.value === ownerCtx && playerRemoteInventoryOwnerMap.remove(entry.key, ownerCtx)) {
                    playerRemoteInventoryMap.remove(entry.key)?.close()
                }
            }
        }

        private inline fun runWithOwner(owner: PluginContext?, crossinline block: () -> Unit) {
            if (owner != null) {
                if (owner.isClosed) return
                ScopedContext.runWith(owner) { block() }
            } else {
                block()
            }
        }

        fun getContainerCounter(player: Player, updateId: Boolean = true): Int {
            val id = playerContainerCounterMap.computeIfAbsent(player.name) { 0 }
            return if (updateId) {
                val newId = id % 100 + 1
                playerContainerCounterMap[player.name] = newId
                newId
            } else id
        }

        @SubscribeEvent
        private fun onQuit(e: PlayerQuitEvent) {
            playerContainerCounterMap.remove(e.player.name)
            val owner = playerRemoteInventoryOwnerMap.remove(e.player.name)
            val remoteInventory = playerRemoteInventoryMap.remove(e.player.name)
            if (remoteInventory != null) {
                runWithOwner(owner) { remoteInventory.close(sendPacket = false) }
            }
        }

        @Awake(LifeCycle.DISABLE)
        private fun onDisable() {
            val disablingCtx = TabooLib.activeContextOrNull()
            if (disablingCtx != null) {
                cleanupOwner(disablingCtx)
                return
            }
            val onlinePlayers: Collection<Player>? = try {
                Bukkit.getOnlinePlayers()
            } catch (_: Throwable) {
                null
            }
            onlinePlayers?.forEach {
                if (playerRemoteInventoryMap.containsKey(it.name)) {
                    playerRemoteInventoryOwnerMap.remove(it.name)
                    playerRemoteInventoryMap.remove(it.name)?.close()
                }
            }
        }

        @Ghost
        @SubscribeEvent
        @Suppress("UnstableApiUsage")
        private fun onReceive(e: PacketReceiveEvent) {
            when (e.packet.name) {
                // 关闭窗口
                "PacketPlayInCloseWindow", "ServerboundContainerClosePacket" -> {
                    // 如果没有正在开启的页面则不处理
                    if (playerRemoteInventoryMap.isEmpty()) {
                        return
                    }
                    val id = e.packet.read<Int>(if (MinecraftVersion.isUniversal) "containerId" else "id")!!
                    val player = e.player
                    val remoteInventory = playerRemoteInventoryMap[player.name]
                    if (remoteInventory != null && (remoteInventory.id == id || id == 0)) {
                        val owner = playerRemoteInventoryOwnerMap.remove(player.name)
                        val removed = playerRemoteInventoryMap.remove(player.name)
                        if (removed != null) {
                            runWithOwner(owner) { removed.close(sendPacket = false) }
                        }
                        try {
                            player.updateInventory()
                        } catch (ex: NoSuchMethodError) {
                            ex.printStackTrace()
                        }
                    }
                }
                // 点击
                "PacketPlayInWindowClick", "ServerboundContainerClickPacket" -> {
                    // 如果没有正在开启的页面则不处理
                    if (playerRemoteInventoryMap.isEmpty()) {
                        return
                    }
                    val id = e.packet.read<Int>(if (MinecraftVersion.isUniversal) "containerId" else "a")!!
                    val player = e.player
                    val remoteInventory = playerRemoteInventoryMap[player.name]
                    if (remoteInventory != null && remoteInventory.id == id) {
                        val owner = playerRemoteInventoryOwnerMap[player.name]
                        if (owner != null && owner.isClosed) {
                            if (playerRemoteInventoryOwnerMap.remove(player.name, owner)) {
                                playerRemoteInventoryMap.remove(player.name, remoteInventory)
                            }
                            return
                        }
                        runWithOwner(owner) { remoteInventory.handleClick(e.packet) }
                    }
                }
                // 重命名
                "PacketPlayInItemName", "ServerboundRenameItemPacket" -> {
                    val text = e.packet.read<String?>(if (MinecraftVersion.isUniversal) "name" else "a") ?: return
                    val player = e.player
                    // 虚拟容器处理
                    val virtualInventory = playerRemoteInventoryMap[player.name]?.inventory
                    if (virtualInventory != null) {
                        val holder = MenuHolder.holderFromInventory(virtualInventory)
                        val builder = holder?.menu
                        if (builder is AnvilCallback) {
                            val owner = holder.ownerContext ?: playerRemoteInventoryOwnerMap[player.name]
                            runWithOwner(owner) { builder.invoke(player, text, virtualInventory) }
                        }
                    }
                    // 普通容器处理
                    else {
                        val openInventory = InventoryViewProxy.getTopInventory(player.openInventory)
                        val holder = MenuHolder.holderFromInventory(openInventory)
                        val builder = holder?.menu
                        if (builder is AnvilCallback) {
                            val owner = holder.ownerContext
                            runWithOwner(owner) { builder.invoke(player, text, openInventory) }
                        }
                    }
                }
            }
        }
    }
}

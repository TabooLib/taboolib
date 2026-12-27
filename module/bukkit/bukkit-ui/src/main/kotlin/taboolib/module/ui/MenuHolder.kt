package taboolib.module.ui

import org.bukkit.Bukkit
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import taboolib.module.ui.type.Chest

/**
 * @author 坏黑
 * @since 2019-05-21 20:28
 */
@Suppress("LeakingThis")
open class MenuHolder(val menu: Chest) : InventoryHolder {

    /**
     * 创建该菜单的插件上下文（用于共享核事件回调上下文传播与按插件精准清理）。
     */
    val ownerContext: PluginContext? = TabooLib.activeContextOrNull()

    init {
        val ctx = ownerContext
        if (ctx != null && !ctx.isClosed && ctx.putIfAbsent(CLEANUP_KEY, java.lang.Boolean.TRUE) == null) {
            ctx.registerCloseableOnce(CLEANUP_KEY, AutoCloseable {
                ClickListener.closeMenusForContext(ctx)
            })
        }
    }

    private val inventory = Bukkit.createInventory(this, if (menu.rows > 0) menu.rows * 9 else menu.slots.size * 9, menu.title)

    override fun getInventory(): Inventory {
        return inventory
    }

    companion object {

        private val CLEANUP_KEY = ContextKey.of<Boolean>("MenuHolder.cleanup")

        fun holderFromInventory(inventory: Inventory): MenuHolder? {
            return inventory.holder as? MenuHolder
        }

        fun fromInventory(inventory: Inventory): Chest? {
            return (inventory.holder as? MenuHolder)?.menu
        }
    }
}

package taboolib.module.ui

import org.bukkit.entity.HumanEntity
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import taboolib.common.TabooLib
import taboolib.common.event.InternalEventBus
import taboolib.common.event.InternalListener
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.runtime.kernel.KernelHooks
import taboolib.common.runtime.kernel.KernelHostHandler
import taboolib.module.nms.MinecraftVersion
import taboolib.module.nms.PacketSendEvent
import taboolib.module.ui.type.impl.ChestImpl
import taboolib.module.ui.virtual.InventoryHandler
import taboolib.module.ui.virtual.VirtualInventory
import taboolib.module.ui.virtual.inject
import taboolib.module.ui.virtual.openVirtualInventory
import taboolib.platform.util.isNotAir
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 允许在 Vanilla Inventory 中使用 Raw Title
 */
@Volatile
var isRawTitleInVanillaInventoryEnabled = false
    private set

private const val RAW_TITLE_HANDLER_ID = "taboolib:bukkit-ui-raw-title"
private val rawTitleLock = Any()
private val rawTitleEnabledContexts = Collections.newSetFromMap(IdentityHashMap<PluginContext, Boolean>())
private var rawTitleWithoutContext = false
private var rawTitleListener: InternalListener? = null
private var rawTitleKernelHandlerRegistered = false

private fun registerRawTitleListener(): InternalListener {
    return InternalEventBus.listen<PacketSendEvent> { e ->
        if (e.packet.name == "PacketPlayOutOpenWindow" || e.packet.name == "ClientboundOpenScreenPacket") {
            // 1.20.5 -> d, 不再是 c
            val field = if (MinecraftVersion.isUniversal) "title" else "c"
            val plain = InventoryHandler.instance.craftChatMessageToPlain(e.packet.read(field)!!)
            if (plain.startsWith('{') && plain.endsWith('}')) {
                e.packet.write(field, InventoryHandler.instance.parseToCraftChatMessage(plain))
            }
        }
    }
}

private fun ensureRawTitleListenerMountedLocked(preferredHost: PluginContext?) {
    if (rawTitleListener != null || (!rawTitleWithoutContext && rawTitleEnabledContexts.isEmpty())) {
        return
    }
    val host = KernelHooks.getCurrentHost()?.takeIf { !it.isClosed } ?: preferredHost?.takeIf { !it.isClosed }
    rawTitleListener = if (host != null) {
        ScopedContext.callWith(host) { registerRawTitleListener() }
    } else {
        registerRawTitleListener()
    }
}

private val rawTitleKernelHandler = object : KernelHostHandler {
    override fun id(): String = RAW_TITLE_HANDLER_ID

    override fun onKernelStart(hostContext: PluginContext) {
        synchronized(rawTitleLock) {
            ensureRawTitleListenerMountedLocked(hostContext)
        }
    }

    override fun onHostHandoff(oldHost: PluginContext, newHost: PluginContext) {
        synchronized(rawTitleLock) {
            rawTitleListener?.cancel()
            rawTitleListener = null
            ensureRawTitleListenerMountedLocked(newHost)
        }
    }

    override fun onKernelStop(lastHost: PluginContext) {
        synchronized(rawTitleLock) {
            rawTitleEnabledContexts.clear()
            rawTitleWithoutContext = false
            isRawTitleInVanillaInventoryEnabled = false
            rawTitleListener?.cancel()
            rawTitleListener = null
        }
    }
}

/**
 * 允许在 Vanilla Inventory 中使用 Raw Title
 *
 * 为什么需要主动启用?
 * 1. 一旦注册 [PacketSendEvent] 事件，就需要注入玩家的 Channel 来启用数据包系统。
 * 2. 对于没有这类需求的用户来说，安装 module-ui 就意味着被迫启用数据包系统，造成不必要的性能损耗。
 *
 * 虚拟菜单不需要开启该选项
 */
@Suppress("NOTHING_TO_INLINE")
inline fun enableRawTitleInVanillaInventory() {
    enableRawTitleInVanillaInventory(TabooLib.callerContextOrNull())
}

fun enableRawTitleInVanillaInventory(ctx: PluginContext?) {
    var shouldRegisterKernelHandler = false
    synchronized(rawTitleLock) {
        if (ctx != null) {
            if (ctx.isClosed || !rawTitleEnabledContexts.add(ctx)) {
                return
            }
        } else {
            if (rawTitleWithoutContext) {
                return
            }
            rawTitleWithoutContext = true
        }
        isRawTitleInVanillaInventoryEnabled = true
        if (!rawTitleKernelHandlerRegistered) {
            rawTitleKernelHandlerRegistered = true
            shouldRegisterKernelHandler = true
        } else {
            ensureRawTitleListenerMountedLocked(ctx)
        }
    }
    if (shouldRegisterKernelHandler) {
        KernelHooks.registerKernelHandler(rawTitleKernelHandler)
        synchronized(rawTitleLock) {
            ensureRawTitleListenerMountedLocked(ctx)
        }
    }
    ctx?.registerCloseableOnce(rawTitleEnabledContexts, AutoCloseable {
        synchronized(rawTitleLock) {
            rawTitleEnabledContexts.remove(ctx)
            if (!rawTitleWithoutContext && rawTitleEnabledContexts.isEmpty()) {
                isRawTitleInVanillaInventoryEnabled = false
                rawTitleListener?.cancel()
                rawTitleListener = null
            }
        }
    })
}

/**
 * 构建一个菜单
 */
inline fun <reified T : Menu> buildMenu(title: String = "chest", builder: T.() -> Unit): Inventory {
    val ctx = TabooLib.callerContextOrNull()
    val prev = if (ctx != null) ScopedContext.push(ctx) else null
    return try {
        val type = if (T::class.java.isInterface) Menu.getImplementation(T::class.java) else T::class.java
        val instance = type.getDeclaredConstructor(String::class.java).newInstance(title) as T
        instance.also(builder).build()
    } finally {
        if (ctx != null) ScopedContext.pop(prev)
    }
}

/**
 * 构建一个菜单并为玩家打开
 */
inline fun <reified T : Menu> HumanEntity.openMenu(title: String = "chest", builder: T.() -> Unit) {
    try {
        openMenu(buildMenu(title, builder))
    } catch (ex: Throwable) {
        ex.printStackTrace()
    }
}

/**
 * 打开一个构建后的菜单
 */
fun HumanEntity.openMenu(buildMenu: Inventory, changeId: Boolean = true) {
    try {
        if (buildMenu is VirtualInventory) {
            val remoteInventory = openVirtualInventory(buildMenu, changeId)
            val basic = MenuHolder.fromInventory(buildMenu)
            if (basic is ChestImpl) {
                remoteInventory.inject(basic)
            }
        } else {
            openInventory(buildMenu)
        }
    } catch (ex: Throwable) {
        ex.printStackTrace()
    }
}

/**
 * 获取当前点击事件下所有受影响的物品
 */
fun InventoryClickEvent.getAffectItems(): List<ItemStack> {
    val items = ArrayList<ItemStack>()
    if (click == ClickType.NUMBER_KEY) {
        val hotbarButton = whoClicked.inventory.getItem(hotbarButton)
        if (hotbarButton.isNotAir()) {
            items += hotbarButton
        }
    }
    if (currentItem.isNotAir()) {
        items += currentItem!!
    }
    return items
}
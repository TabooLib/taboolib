package taboolib.module.ui

import org.bukkit.Material
import org.bukkit.event.inventory.DragType
import org.bukkit.event.player.PlayerItemHeldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.TabooLib
import taboolib.common.platform.KernelScoped
import taboolib.common.runtime.ScopedContext
import taboolib.module.nms.Packet
import taboolib.module.nms.PacketReceiveEvent
import taboolib.module.ui.type.Anvil
import taboolib.module.ui.type.Chest
import taboolib.module.ui.type.impl.ChestImpl
import taboolib.module.ui.virtual.InventoryHandler
import taboolib.module.ui.virtual.RemoteInventory
import taboolib.module.ui.virtual.VirtualInventory
import taboolib.module.ui.virtual.inject
import taboolib.module.ui.virtual.openVirtualInventory
import taboolib.module.ui.virtual.virtualize
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 6.5 共享核 `bukkit-ui` 多插件上下文隔离、热卸载清理与零泄漏回归测试。
 */
class BukkitUiIsolationTest {

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        UiTestHarness.installMockServer()
        InventoryHandler.playerRemoteInventoryMap.clear()
        InventoryHandler.playerRemoteInventoryOwnerMap.clear()
        InventoryHandler.playerContainerCounterMap.clear()
    }

    @AfterEach
    fun tearDown() {
        InventoryHandler.playerRemoteInventoryMap.clear()
        InventoryHandler.playerRemoteInventoryOwnerMap.clear()
        InventoryHandler.playerContainerCounterMap.clear()
    }

    @Test
    fun testKernelScopedAnnotationsPresentOnSharedListeners() {
        assertTrue(ClickListener::class.java.isAnnotationPresent(KernelScoped::class.java))
        assertTrue(InventoryHandler.Companion::class.java.isAnnotationPresent(KernelScoped::class.java))
    }

    @Test
    fun testDualPluginClickDragCloseRouteToExactOwnerContextWithoutCrosstalk() {
        val sessionA = UiTestHarness.createPluginSession("UiPluginA", tempDir)
        val sessionB = UiTestHarness.createPluginSession("UiPluginB", tempDir)
        try {
            val playerA = UiTestHarness.createMockPlayer("PlayerA")
            val playerB = UiTestHarness.createMockPlayer("PlayerB")
            UiTestHarness.onlinePlayers.addAll(listOf(playerA.player, playerB.player))

            val eventsA = mutableListOf<String>()
            val eventsB = mutableListOf<String>()

            val invA = ScopedContext.callWith(sessionA.context) {
                buildMenu<Chest>("MenuA") {
                    rows(1)
                    onBuild { _, _ -> eventsA += "open:${TabooLib.activeContext().pluginId}" }
                    onClick(lock = false) {
                        eventsA += "${it.clickType}:${TabooLib.activeContext().pluginId}"
                    }
                    onClose {
                        eventsA += "close:${TabooLib.activeContext().pluginId}"
                    }
                }
            }
            val invB = ScopedContext.callWith(sessionB.context) {
                buildMenu<Chest>("MenuB") {
                    rows(1)
                    onBuild { _, _ -> eventsB += "open:${TabooLib.activeContext().pluginId}" }
                    onClick(lock = false) {
                        eventsB += "${it.clickType}:${TabooLib.activeContext().pluginId}"
                    }
                    onClose {
                        eventsB += "close:${TabooLib.activeContext().pluginId}"
                    }
                }
            }

            assertSame(sessionA.context, MenuHolder.holderFromInventory(invA)?.ownerContext)
            assertSame(sessionB.context, MenuHolder.holderFromInventory(invB)?.ownerContext)

            val viewA = playerA.player.openInventory(invA)!!
            val viewB = playerB.player.openInventory(invB)!!

            // 模拟宿主/Bukkit 无上下文派发，共享 ClickListener 必须精确切入各自插件的 PluginContext
            assertNull(TabooLib.activeContextOrNull())
            ClickListener.onOpen(UiTestHarness.createOpenEvent(viewA))
            ClickListener.onOpen(UiTestHarness.createOpenEvent(viewB))

            ClickListener.onClick(UiTestHarness.createClickEvent(viewA, 0))
            ClickListener.onClick(UiTestHarness.createClickEvent(viewB, 0))

            ClickListener.onDrag(UiTestHarness.createDragEvent(viewA, ItemStack(Material.STONE), null, DragType.SINGLE, mapOf(0 to ItemStack(Material.STONE))))
            ClickListener.onDrag(UiTestHarness.createDragEvent(viewB, ItemStack(Material.STONE), null, DragType.SINGLE, mapOf(0 to ItemStack(Material.STONE))))

            ClickListener.onClose(UiTestHarness.createCloseEvent(viewA))
            ClickListener.onClose(UiTestHarness.createCloseEvent(viewB))

            assertEquals(listOf("open:UiPluginA", "CLICK:UiPluginA", "DRAG:UiPluginA", "close:UiPluginA"), eventsA)
            assertEquals(listOf("open:UiPluginB", "CLICK:UiPluginB", "DRAG:UiPluginB", "close:UiPluginB"), eventsB)
            assertNull(TabooLib.activeContextOrNull(), "ScopedContext must be restored after dispatch")
        } finally {
            runCatching { sessionA.context.close() }
            runCatching { sessionB.context.close() }
        }
    }

    @Test
    fun testPluginAUnloadClosesItsMenusBlocksCallbacksAndLeavesPluginBIntact() {
        val sessionA = UiTestHarness.createPluginSession("UnloadA", tempDir)
        val sessionB = UiTestHarness.createPluginSession("UnloadB", tempDir)
        try {
            val playerA = UiTestHarness.createMockPlayer("ViewerA")
            val playerB = UiTestHarness.createMockPlayer("ViewerB")
            UiTestHarness.onlinePlayers.addAll(listOf(playerA.player, playerB.player))

            val callbacksA = AtomicInteger(0)
            val callbacksB = AtomicInteger(0)
            val lastCtxB = AtomicReference<String>("")

            val invA = ScopedContext.callWith(sessionA.context) {
                buildMenu<Chest>("MenuA") {
                    rows(1)
                    handLocked(true)
                    onBuild { _, _ -> callbacksA.incrementAndGet() }
                    onClick(lock = false) { callbacksA.incrementAndGet() }
                    onClose { callbacksA.incrementAndGet() }
                }
            }
            val invB = ScopedContext.callWith(sessionB.context) {
                buildMenu<Chest>("MenuB") {
                    rows(1)
                    handLocked(true)
                    onClick(lock = false) {
                        callbacksB.incrementAndGet()
                        lastCtxB.set(TabooLib.activeContext().pluginId)
                    }
                }
            }

            val viewA = playerA.player.openInventory(invA)!!
            val viewB = playerB.player.openInventory(invB)!!

            // 卸载插件 A（直接触发 ctxA.close()）
            sessionA.context.close()

            // 1. 仅玩家 A 的菜单被自动关闭，玩家 B 的菜单保持打开
            assertEquals(1, playerA.closeCount, "PluginA's open menu must be closed automatically on ctxA.close()")
            assertEquals(0, playerB.closeCount, "PluginB's open menu must NOT be closed when PluginA unloads")
            assertEquals(0, callbacksA.get(), "Closed plugin's closeCallback must not execute after ctxA.close()")

            // 2. 即便有滞后事件到达旧 viewA，点击/拖拽必须被取消防盗取且绝不回调已卸载插件
            val staleClick = UiTestHarness.createClickEvent(viewA, 0)
            val staleDrag = UiTestHarness.createDragEvent(viewA, ItemStack(Material.DIAMOND), null, DragType.SINGLE, mapOf(0 to ItemStack(Material.DIAMOND)))
            ClickListener.onOpen(UiTestHarness.createOpenEvent(viewA))
            ClickListener.onClick(staleClick)
            ClickListener.onDrag(staleDrag)
            ClickListener.onClose(UiTestHarness.createCloseEvent(viewA))
            assertTrue(staleClick.isCancelled, "Stale click on closed plugin menu must be cancelled to prevent item theft")
            assertTrue(staleDrag.isCancelled, "Stale drag on closed plugin menu must be cancelled")
            assertEquals(0, callbacksA.get())

            // 若玩家视图仍指向已关闭菜单，手部监听不再永久锁手
            playerA.openView = viewA
            val heldAfterUnload = PlayerItemHeldEvent(playerA.player, 0, 1)
            ClickListener.onItemHeld(heldAfterUnload)
            assertFalse(heldAfterUnload.isCancelled)

            // 3. 插件 B 交互完全正常
            val clickB = UiTestHarness.createClickEvent(viewB, 0)
            ClickListener.onClick(clickB)
            assertEquals(1, callbacksB.get())
            assertEquals("UnloadB", lastCtxB.get())
            val heldB = PlayerItemHeldEvent(playerB.player, 0, 1)
            ClickListener.onItemHeld(heldB)
            assertTrue(heldB.isCancelled, "PluginB handLocked must remain active")
        } finally {
            runCatching { sessionA.context.close() }
            runCatching { sessionB.context.close() }
        }
    }

    private interface CustomMenu : Chest
    private class CustomMenuImplA(title: String) : ChestImpl(title), CustomMenu
    private class CustomMenuImplB(title: String) : ChestImpl(title), CustomMenu

    @Test
    fun testMenuImplementationRegistryIsScopedPerPluginContext() {
        val sessionA = UiTestHarness.createPluginSession("RegA", tempDir)
        val sessionB = UiTestHarness.createPluginSession("RegB", tempDir)
        try {
            ScopedContext.runWith(sessionA.context) {
                Menu.registerImplementation(CustomMenu::class.java, CustomMenuImplA::class.java)
            }
            ScopedContext.runWith(sessionB.context) {
                Menu.registerImplementation(CustomMenu::class.java, CustomMenuImplB::class.java)
            }

            assertEquals(
                CustomMenuImplA::class.java,
                ScopedContext.callWith(sessionA.context) { Menu.getImplementation(CustomMenu::class.java) }
            )
            assertEquals(
                CustomMenuImplB::class.java,
                ScopedContext.callWith(sessionB.context) { Menu.getImplementation(CustomMenu::class.java) }
            )

            // 卸载插件 A 后，插件 A 槽位清空，插件 B 注册不受影响
            sessionA.context.close()
            assertEquals(
                CustomMenuImplB::class.java,
                ScopedContext.callWith(sessionB.context) { Menu.getImplementation(CustomMenu::class.java) }
            )
            assertThrows(IllegalStateException::class.java) {
                Menu.getImplementation(CustomMenu::class.java)
            }
        } finally {
            runCatching { sessionA.context.close() }
            runCatching { sessionB.context.close() }
        }
    }

    @Test
    fun testVirtualInventoryHandlerOwnerIsolationUnloadCleanupAndClosedGuard() {
        val sessionA = UiTestHarness.createPluginSession("VirtA", tempDir)
        val sessionB = UiTestHarness.createPluginSession("VirtB", tempDir)
        try {
            val playerA = UiTestHarness.createMockPlayer("VirtPlayerA")
            val playerB = UiTestHarness.createMockPlayer("VirtPlayerB")
            val sharedPlayer = UiTestHarness.createMockPlayer("VirtShared")

            val clickedA = AtomicReference<String>("")
            val clickedB = AtomicReference<String>("")
            val closedA = AtomicInteger(0)
            val closedB = AtomicInteger(0)

            val invA = ScopedContext.callWith(sessionA.context) {
                buildMenu<Chest>("VA") {
                    rows(1)
                    onClose { closedA.incrementAndGet() }
                }
            }.virtualize()
            val invB = ScopedContext.callWith(sessionB.context) {
                buildMenu<Chest>("VB") {
                    rows(1)
                    onClose { closedB.incrementAndGet() }
                }
            }.virtualize()

            val remoteA = FakeRemoteInventory(11, playerA.player, invA, "VA") {
                clickedA.set(TabooLib.activeContextOrNull()?.pluginId ?: "NONE")
            }
            val remoteB = FakeRemoteInventory(22, playerB.player, invB, "VB") {
                clickedB.set(TabooLib.activeContextOrNull()?.pluginId ?: "NONE")
            }
            invA.remoteInventory = remoteA
            invB.remoteInventory = remoteB
            val remoteSharedB = FakeRemoteInventory(33, sharedPlayer.player, invB, "VB-Shared") {
                clickedB.set("SHARED:${TabooLib.activeContextOrNull()?.pluginId}")
            }

            ScopedContext.runWith(sessionA.context) {
                remoteA.inject(MenuHolder.fromInventory(invA) as ChestImpl)
                InventoryHandler.playerRemoteInventoryMap[playerA.name] = remoteA
                InventoryHandler.bindOwner(playerA.name, sessionA.context)

                // Plugin A first owns sharedPlayer, then Plugin B overwrites sharedPlayer
                InventoryHandler.playerRemoteInventoryMap[sharedPlayer.name] = remoteA
                InventoryHandler.bindOwner(sharedPlayer.name, sessionA.context)
            }
            ScopedContext.runWith(sessionB.context) {
                remoteB.inject(MenuHolder.fromInventory(invB) as ChestImpl)
                InventoryHandler.playerRemoteInventoryMap[playerB.name] = remoteB
                InventoryHandler.bindOwner(playerB.name, sessionB.context)

                InventoryHandler.playerRemoteInventoryMap[sharedPlayer.name] = remoteSharedB
                InventoryHandler.bindOwner(sharedPlayer.name, sessionB.context)
            }

            val onReceive = InventoryHandler.Companion::class.java.getDeclaredMethod("onReceive", PacketReceiveEvent::class.java).apply {
                isAccessible = true
            }
            val onQuit = InventoryHandler.Companion::class.java.getDeclaredMethod("onQuit", PlayerQuitEvent::class.java).apply {
                isAccessible = true
            }

            // 1. 两个插件同时在线时，WindowClick 各自精确切入所属插件上下文
            onReceive.invoke(InventoryHandler.Companion, PacketReceiveEvent(playerA.player, FakePacket("ServerboundContainerClickPacket", mapOf("containerId" to 11, "a" to 11))))
            onReceive.invoke(InventoryHandler.Companion, PacketReceiveEvent(playerB.player, FakePacket("ServerboundContainerClickPacket", mapOf("containerId" to 22, "a" to 22))))
            assertEquals("VirtA", clickedA.get())
            assertEquals("VirtB", clickedB.get())

            // 2. 插件 A 卸载：立即清理 playerA（零泄漏），绝不误删已被插件 B 覆盖的 sharedPlayer，且不触发已关闭插件的 onClose
            sessionA.context.close()
            assertFalse(InventoryHandler.playerRemoteInventoryMap.containsKey(playerA.name))
            assertFalse(InventoryHandler.playerRemoteInventoryOwnerMap.containsKey(playerA.name))
            assertEquals(1, remoteA.closeInvocations, "RemoteInventory.close() should send close packet on owner unload")
            assertEquals(0, closedA.get(), "Closed plugin's menu closeCallback must NOT execute during unload cleanup")

            assertSame(remoteSharedB, InventoryHandler.playerRemoteInventoryMap[sharedPlayer.name], "PluginA unload must not evict PluginB's overwritten entry")
            assertSame(sessionB.context, InventoryHandler.playerRemoteInventoryOwnerMap[sharedPlayer.name])

            // 3. 回归验证：即使缓存里存在已关闭上下文，WindowClick / CloseWindow / AnvilRename / Quit 也绝不落入 else 执行已关闭回调
            clickedA.set("")
            InventoryHandler.playerRemoteInventoryMap[playerA.name] = remoteA
            InventoryHandler.playerRemoteInventoryOwnerMap[playerA.name] = sessionA.context
            onReceive.invoke(InventoryHandler.Companion, PacketReceiveEvent(playerA.player, FakePacket("ServerboundContainerClickPacket", mapOf("containerId" to 11, "a" to 11))))
            assertEquals("", clickedA.get(), "WindowClick for closed plugin must never fall through and invoke handleClick")
            assertFalse(InventoryHandler.playerRemoteInventoryMap.containsKey(playerA.name), "Stale closed entry must be evicted")

            // Anvil rename regression for closed plugin
            val anvilHit = AtomicInteger(0)
            val closedAnvil = ScopedContext.callWith(sessionB.context) {
                buildMenu<Anvil>("AnvilB") {
                    onRename { _, _, _ -> anvilHit.incrementAndGet() }
                }
            }
            val anvilPlayer = UiTestHarness.createMockPlayer("AnvilP")
            anvilPlayer.player.openInventory(closedAnvil)
            onReceive.invoke(InventoryHandler.Companion, PacketReceiveEvent(anvilPlayer.player, FakePacket("ServerboundRenameItemPacket", mapOf("name" to "ok", "a" to "ok"))))
            assertEquals(1, anvilHit.get())

            // Quit cleans up playerB and triggers B's close callback in B's context
            onQuit.invoke(InventoryHandler.Companion, PlayerQuitEvent(playerB.player, ""))
            assertEquals(1, closedB.get())
            assertFalse(InventoryHandler.playerRemoteInventoryMap.containsKey(playerB.name))

            // Closing sessionB clears sharedPlayer and prevents closed anvil rename
            sessionB.context.close()
            assertTrue(InventoryHandler.playerRemoteInventoryMap.isEmpty())
            assertTrue(InventoryHandler.playerRemoteInventoryOwnerMap.isEmpty())
            onReceive.invoke(InventoryHandler.Companion, PacketReceiveEvent(anvilPlayer.player, FakePacket("ServerboundRenameItemPacket", mapOf("name" to "afterClose", "a" to "afterClose"))))
            assertEquals(1, anvilHit.get(), "Closed plugin's AnvilCallback must never run")
        } finally {
            runCatching { sessionA.context.close() }
            runCatching { sessionB.context.close() }
        }
    }

    @Test
    fun testClickListenerOnDisableClosesOnlyDisablingPluginMenus() {
        val sessionA = UiTestHarness.createPluginSession("DisableA", tempDir)
        val sessionB = UiTestHarness.createPluginSession("DisableB", tempDir)
        try {
            val playerA = UiTestHarness.createMockPlayer("DisViewerA")
            val playerB = UiTestHarness.createMockPlayer("DisViewerB")
            UiTestHarness.onlinePlayers.addAll(listOf(playerA.player, playerB.player))

            val invA = ScopedContext.callWith(sessionA.context) { buildMenu<Chest>("DA") { rows(1) } }
            val invB = ScopedContext.callWith(sessionB.context) { buildMenu<Chest>("DB") { rows(1) } }
            playerA.player.openInventory(invA)
            playerB.player.openInventory(invB)

            // Disable Plugin A -> closes only playerA's menu
            ScopedContext.runWith(sessionA.context) { ClickListener.onDisable() }
            assertEquals(1, playerA.closeCount)
            assertEquals(0, playerB.closeCount)

            // Global disable (no active context) -> closes remaining playerB's menu
            ClickListener.onDisable()
            assertEquals(1, playerB.closeCount)
        } finally {
            runCatching { sessionA.context.close() }
            runCatching { sessionB.context.close() }
        }
    }

    @Test
    fun testOpenVirtualInventoryOffThreadWithoutScopedContextUsesMenuOwnerContext() {
        val session = UiTestHarness.createPluginSession("AsyncVirt", tempDir)
        val instanceField = InventoryHandler::class.java.getDeclaredField("instance\$delegate").apply {
            isAccessible = true
        }
        val lazyDelegate = instanceField.get(null)
        val valueField = lazyDelegate.javaClass.getDeclaredField("_value").apply {
            isAccessible = true
        }
        val originalValue = valueField.get(lazyDelegate)
        try {
            val player = UiTestHarness.createMockPlayer("AsyncVirtViewer")
            val inv = ScopedContext.callWith(session.context) {
                buildMenu<Chest>("AsyncVirtMenu") {
                    rows(1)
                    virtualize()
                }
            } as VirtualInventory

            val fakeRemote = FakeRemoteInventory(77, player.player, inv, "AsyncVirtMenu") {}
            val fakeHandler = object : InventoryHandler() {
                override fun craftChatMessageToPlain(message: Any): String = message.toString()
                override fun parseToCraftChatMessage(source: String): Any = source
                override fun openInventory(
                    player: org.bukkit.entity.Player,
                    inventory: VirtualInventory,
                    cursorItem: ItemStack,
                    updateId: Boolean,
                ): RemoteInventory = fakeRemote
            }
            valueField.set(lazyDelegate, fakeHandler)

            // 模拟虚拟线程：非主线程且无 ScopedContext 绑定
            UiTestHarness.primaryThread = false
            assertNull(taboolib.common.TabooLib.activeContextOrNull())
            val opened = player.player.openVirtualInventory(inv)
            assertSame(fakeRemote, opened)
            assertSame(session.context, InventoryHandler.playerRemoteInventoryOwnerMap[player.name])
            assertTrue(UiTestHarness.calledEvents.any { it is org.bukkit.event.inventory.InventoryOpenEvent })
        } finally {
            UiTestHarness.primaryThread = true
            valueField.set(lazyDelegate, originalValue)
            runCatching { session.context.close() }
        }
    }

    private class FakeRemoteInventory(
        override val id: Int,
        override val viewer: org.bukkit.entity.Player,
        override val inventory: VirtualInventory,
        override val title: String,
        private val onHandleClick: () -> Unit,
    ) : RemoteInventory {
        private var closeCb: (() -> Unit)? = null
        var closeInvocations = 0

        override fun close(sendPacket: Boolean) {
            closeInvocations++
            closeCb?.invoke()
        }
        override fun sendSlotChange(slot: Int, itemStack: ItemStack) {}
        override fun sendCarriedChange(itemStack: ItemStack) {}
        override fun refresh(contents: List<ItemStack>, storageContents: List<ItemStack>?, cursorItem: ItemStack) {}
        override fun onClick(callback: RemoteInventory.ClickEvent.() -> Unit) {}
        override fun onClose(callback: () -> Unit) {
            closeCb = callback
        }
        override fun handleClick(packet: Packet) {
            onHandleClick()
        }
    }

    private class FakePacket(
        override val name: String,
        private val fields: Map<String, Any>,
    ) : Packet() {
        override var source: Any = fields
        override val fullyName: String = name
        override val nameInMojang: String? = name
        override val nameInSpigot: String? = name
        @Suppress("UNCHECKED_CAST")
        override fun <T> read(name: String, remap: Boolean): T? = fields[name] as T?
        override fun write(name: String, value: Any?, remap: Boolean) {}
        override fun overwrite(newPacket: Any) {
            source = newPacket
        }
    }
}

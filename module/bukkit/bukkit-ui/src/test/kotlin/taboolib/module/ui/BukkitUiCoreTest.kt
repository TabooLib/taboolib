package taboolib.module.ui

import org.bukkit.Material
import org.bukkit.event.inventory.ClickType as BukkitClickType
import org.bukkit.event.inventory.DragType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerItemHeldEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.metadata.FixedMetadataValue
import org.bukkit.entity.Item
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.runtime.ScopedContext
import taboolib.module.ui.type.Anvil
import taboolib.module.ui.type.Chest
import taboolib.module.ui.type.Hopper
import taboolib.module.ui.type.PageableChest
import taboolib.module.ui.type.StorableChest
import taboolib.module.ui.type.Stored
import taboolib.module.ui.type.impl.AnvilImpl
import taboolib.module.ui.type.impl.ChestImpl
import taboolib.module.ui.type.impl.HopperImpl
import taboolib.module.ui.type.impl.PageableChestImpl
import taboolib.module.ui.type.impl.StorableChestImpl
import taboolib.module.ui.virtual.VirtualInventory
import taboolib.platform.util.Slots
import taboolib.platform.util.buildItem
import java.lang.reflect.Proxy
import java.nio.file.Path

class BukkitUiCoreTest {

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        UiTestHarness.installMockServer()
    }

    @Test
    fun testChestMapLayoutSlotsAndPresetItems() {
        val stone = ItemStack(Material.STONE, 1)
        val diamond = ItemStack(Material.DIAMOND, 3)

        val inv = buildMenu<Chest>("Layout Test") {
            map(
                "#########",
                "#A  B  A#",
                "#########"
            )
            set('#', stone)
            set('A', diamond)
        }

        val chest = MenuHolder.fromInventory(inv) as ChestImpl
        assertEquals(3, chest.rows)
        assertEquals(27, inv.size)
        assertEquals('#', chest.getSlot(0))
        assertEquals('A', chest.getSlot(10))
        assertEquals('B', chest.getSlot(13))
        assertEquals(' ', chest.getSlot(99))
        assertEquals(listOf(10, 16), chest.getSlots('A'))
        assertEquals(10, chest.getFirstSlot('A'))
        assertEquals(-1, chest.getFirstSlot('Z'))

        assertEquals(Material.STONE, inv.getItem(0)?.type)
        assertEquals(Material.DIAMOND, inv.getItem(10)?.type)
        assertEquals(3, inv.getItem(10)?.amount)
        assertEquals(Material.DIAMOND, inv.getItem(16)?.type)
        assertNull(inv.getItem(11))
    }

    @Test
    fun testChestClickDragCloseAndHandLocked() {
        val session = UiTestHarness.createPluginSession("UiCorePlugin", tempDir)
        try {
            val playerState = UiTestHarness.createMockPlayer("Alice")
            val clickedSlots = mutableListOf<String>()
            var dragSawEvent = false
            var closeCount = 0

            val inv = ScopedContext.callWith(session.context) {
                buildMenu<Chest>("Interact Test") {
                    map(
                        "####A####",
                        "         "
                    )
                    handLocked(true)
                    set('A', ItemStack(Material.EMERALD))
                    set(9, ItemStack(Material.GOLD_INGOT))
                    onClick('A') {
                        clickedSlots += "char:${it.slot}:${it.rawSlot}"
                    }
                    onClick(9) {
                        clickedSlots += "int:${it.rawSlot}"
                    }
                    onClick(lock = false) {
                        if (it.clickType == ClickType.DRAG) {
                            dragSawEvent = true
                        }
                    }
                    onClose(once = true, skipUpdateTitle = true) {
                        closeCount++
                    }
                }
            }

            val chest = MenuHolder.fromInventory(inv) as ChestImpl
            val view = playerState.player.openInventory(inv)!!
            ClickListener.onOpen(UiTestHarness.createOpenEvent(view))

            // onBuild populated slot 9
            assertEquals(Material.GOLD_INGOT, inv.getItem(9)?.type)
            assertTrue(chest.isOpened)

            // Click char 'A' (rawSlot 4) -> cancelled and invokes char callback
            val clickA = UiTestHarness.createClickEvent(view, 4)
            ClickListener.onClick(clickA)
            assertTrue(clickA.isCancelled)
            assertEquals(listOf("char:A:4"), clickedSlots)

            // Click int slot 9 -> cancelled and invokes int callback
            val click9 = UiTestHarness.createClickEvent(view, 9)
            ClickListener.onClick(click9)
            assertTrue(click9.isCancelled)
            assertEquals(listOf("char:A:4", "int:9"), clickedSlots)

            // Drag triggers lock=false listener with ClickType.DRAG, not char/int CLICK-only callbacks
            val dragEvent = UiTestHarness.createDragEvent(
                view,
                ItemStack(Material.IRON_INGOT, 2),
                ItemStack(Material.IRON_INGOT, 1),
                DragType.SINGLE,
                mapOf(4 to ItemStack(Material.IRON_INGOT, 1))
            )
            ClickListener.onDrag(dragEvent)
            assertTrue(dragSawEvent)
            assertEquals(2, clickedSlots.size)

            // handLocked blocks NUMBER_KEY on held slot (0), PlayerItemHeldEvent, PlayerSwapHandItemsEvent, PlayerDropItemEvent
            playerState.playerInventory.heldItemSlot = 0
            val hotbarClick = UiTestHarness.createClickEvent(
                view,
                10,
                click = BukkitClickType.NUMBER_KEY,
                action = InventoryAction.HOTBAR_SWAP,
                hotbarButton = 0
            )
            ClickListener.onClick(hotbarClick)
            assertTrue(hotbarClick.isCancelled)

            val heldEvent = PlayerItemHeldEvent(playerState.player, 0, 1)
            ClickListener.onItemHeld(heldEvent)
            assertTrue(heldEvent.isCancelled)

            val swapEvent = PlayerSwapHandItemsEvent(playerState.player, ItemStack(Material.STONE), ItemStack(Material.AIR))
            ClickListener.onSwap(swapEvent)
            assertTrue(swapEvent.isCancelled)

            val mockDropItem = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Item::class.java)) { _, m, _ ->
                if (m.name == "hasMetadata") false else null
            } as Item
            val dropEvent = PlayerDropItemEvent(playerState.player, mockDropItem)
            ClickListener.onDropItem(dropEvent)
            assertTrue(dropEvent.isCancelled)

            // handLocked = false unlocks them
            chest.handLocked(false)
            val heldEventUnlocked = PlayerItemHeldEvent(playerState.player, 0, 1)
            ClickListener.onItemHeld(heldEventUnlocked)
            assertFalse(heldEventUnlocked.isCancelled)

            // Close skipped while isUpdateTitle = true
            chest.isUpdateTitle = true
            ClickListener.onClose(UiTestHarness.createCloseEvent(view))
            assertEquals(0, closeCount)

            // Normal close fires once (once = true)
            chest.isUpdateTitle = false
            ClickListener.onClose(UiTestHarness.createCloseEvent(view))
            ClickListener.onClose(UiTestHarness.createCloseEvent(view))
            assertEquals(1, closeCount)
        } finally {
            session.context.close()
        }
    }

    @Test
    fun testPageableChestMultiPageBoundariesAndRollWrapping() {
        val session = UiTestHarness.createPluginSession("PageablePlugin", tempDir)
        try {
            val playerState = UiTestHarness.createMockPlayer("Bob")
            val clickedElements = mutableListOf<String>()
            var pageChangeCount = 0

            val inv = ScopedContext.callWith(session.context) {
                buildMenu<PageableChest<String>>("Page %p") {
                    rows(2)
                    slots(listOf(0, 1)) // 2 slots per page
                    elements { listOf("E0", "E1", "E2", "E3", "E4") } // 5 items -> 3 pages (0, 1, 2)
                    onGenerate { _, element, _, _ ->
                        buildItem(Material.PAPER) { name = element }
                    }
                    onClick { _, element ->
                        clickedElements += element
                    }
                    setNextPage(17, roll = true) { _, _ -> ItemStack(Material.ARROW) }
                    setPreviousPage(9, roll = true) { _, _ -> ItemStack(Material.SPECTRAL_ARROW) }
                    onPageChange { pageChangeCount++ }
                }
            }

            val menu = MenuHolder.fromInventory(inv) as PageableChestImpl<String>
            var view = playerState.player.openInventory(inv)!!
            ClickListener.onOpen(UiTestHarness.createOpenEvent(view))

            // Page 0: E0, E1
            assertEquals(0, menu.page)
            assertEquals("Page 1", menu.createTitle())
            assertFalse(menu.hasPreviousPage())
            assertTrue(menu.hasNextPage())
            assertEquals("E0", inv.getItem(0)?.itemMeta?.displayName)
            assertEquals("E1", inv.getItem(1)?.itemMeta?.displayName)

            // Click element E1 at slot 1
            val clickE1 = UiTestHarness.createClickEvent(view, 1)
            ClickListener.onClick(clickE1)
            assertTrue(clickE1.isCancelled)
            assertEquals(listOf("E1"), clickedElements)

            // Roll backwards from page 0 -> MUST jump to actual last page (index 2, containing E4), NOT index 1!
            ClickListener.onClick(UiTestHarness.createClickEvent(view, 9))
            assertEquals(2, menu.page, "Rolling back from page 0 with 5 elements / 2 slots must land on page 2")
            assertEquals("Page 3", menu.createTitle())
            assertTrue(menu.hasPreviousPage())
            assertFalse(menu.hasNextPage())
            assertEquals(1, pageChangeCount)

            val page2Inv = playerState.openedInventories.last()
            view = playerState.player.openInventory
            ClickListener.onOpen(UiTestHarness.createOpenEvent(view))
            assertEquals("E4", page2Inv.getItem(0)?.itemMeta?.displayName)
            assertNull(page2Inv.getItem(1))

            // Roll forward from last page (2) -> wraps back to page 0
            ClickListener.onClick(UiTestHarness.createClickEvent(view, 17))
            assertEquals(0, menu.page)
            assertEquals(2, pageChangeCount)
        } finally {
            session.context.close()
        }
    }

    @Test
    fun testPageableChestEmptyElementsAndEmptySlotsNeverCrashOrGoNegative() {
        val session = UiTestHarness.createPluginSession("PageableEdgePlugin", tempDir)
        try {
            val playerState = UiTestHarness.createMockPlayer("Charlie")

            // Empty menuSlots must not throw ArithmeticException (/ by zero)
            val emptySlotsInv = ScopedContext.callWith(session.context) {
                buildMenu<PageableChest<String>>("Empty Slots") {
                    rows(1)
                    elements { listOf("A", "B") }
                }
            }
            val emptySlotsMenu = MenuHolder.fromInventory(emptySlotsInv) as PageableChestImpl<String>
            assertFalse(emptySlotsMenu.hasNextPage())
            assertFalse(emptySlotsMenu.hasPreviousPage())

            // Single-page (< slots.size) rolling previous page must stay at page 0 (never -1)
            val singlePageInv = ScopedContext.callWith(session.context) {
                buildMenu<PageableChest<String>>("Single Page %p") {
                    rows(2)
                    slots(listOf(0, 1, 2, 3))
                    elements { listOf("OnlyOne") }
                    setPreviousPage(9, roll = true) { _, _ -> ItemStack(Material.ARROW) }
                }
            }
            val singlePageMenu = MenuHolder.fromInventory(singlePageInv) as PageableChestImpl<String>
            val view = playerState.player.openInventory(singlePageInv)!!
            ClickListener.onOpen(UiTestHarness.createOpenEvent(view))

            ClickListener.onClick(UiTestHarness.createClickEvent(view, 9))
            assertEquals(0, singlePageMenu.page, "Rolling previous page on 1-page menu must not produce negative page index")
            assertEquals("Single Page 1", singlePageMenu.createTitle())
        } finally {
            session.context.close()
        }
    }

    @Test
    fun testStorableChestRulesPlacePickupSwapShiftClickAndConsumeSlots() {
        val session = UiTestHarness.createPluginSession("StorablePlugin", tempDir)
        try {
            val playerState = UiTestHarness.createMockPlayer("Dana")
            val shadowStore = arrayOfNulls<ItemStack>(18)
            val inv = ScopedContext.callWith(session.context) {
                buildMenu<StorableChest>("Vault") {
                    rows(2)
                    autoStack(true)
                    rule {
                        // Only slots 0..2 accept DIAMONDS; all other slots are locked decoration
                        checkSlot { _, item, slot -> slot in 0..2 && item.type == Material.DIAMOND }
                        firstSlot { _, _ -> (0..2).firstOrNull { shadowStore[it] == null } ?: -1 }
                        mergeSlots { _, _ -> listOf(0, 1, 2) }
                        readItem { _, slot -> shadowStore.getOrNull(slot) }
                        writeItem { inventory, item, slot ->
                            shadowStore[slot] = item.takeUnless { it.type == Material.AIR || it.amount <= 0 }
                            inventory.setItem(slot, item)
                        }
                    }
                }
            }
            val storable = MenuHolder.fromInventory(inv) as StorableChestImpl
            val view = playerState.player.openInventory(inv)!!

            // 1. Place allowed item (DIAMOND x10) in slot 0
            playerState.cursor = ItemStack(Material.DIAMOND, 10)
            val placeOk = UiTestHarness.createClickEvent(view, 0, BukkitClickType.LEFT, InventoryAction.PLACE_ALL)
            ClickListener.onClick(placeOk)
            assertTrue(placeOk.isCancelled)
            assertEquals(10, shadowStore[0]?.amount)
            assertNull(playerState.cursor)

            // 2. Place disallowed item (STONE) in slot 0 -> denied, cursor untouched
            playerState.cursor = ItemStack(Material.STONE, 5)
            val placeDenied = UiTestHarness.createClickEvent(view, 0, BukkitClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR)
            ClickListener.onClick(placeDenied)
            assertTrue(placeDenied.isCancelled)
            assertEquals(Material.DIAMOND, shadowStore[0]?.type)
            assertEquals(Material.STONE, playerState.cursor?.type)

            // 3. Place allowed item in locked slot 5 -> denied
            playerState.cursor = ItemStack(Material.DIAMOND, 4)
            val placeLocked = UiTestHarness.createClickEvent(view, 5, BukkitClickType.LEFT, InventoryAction.PLACE_ALL)
            ClickListener.onClick(placeLocked)
            assertTrue(placeLocked.isCancelled)
            assertNull(shadowStore[5])
            assertEquals(4, playerState.cursor?.amount)
            playerState.cursor = null

            // 4. Shift-click DIAMOND x60 from player inventory -> merges 54 into slot 0 (cap 64) and spills 6 into slot 1
            playerState.playerInventory.setItem(9, ItemStack(Material.DIAMOND, 60))
            val shiftIntoUi = UiTestHarness.createClickEvent(
                view,
                inv.size, // bottom rawSlot 18 -> player slot 9
                BukkitClickType.SHIFT_LEFT,
                InventoryAction.MOVE_TO_OTHER_INVENTORY
            )
            ClickListener.onClick(shiftIntoUi)
            assertTrue(shiftIntoUi.isCancelled)
            assertEquals(64, shadowStore[0]?.amount)
            assertEquals(6, shadowStore[1]?.amount)

            // 5. Pickup half from slot 1 (6 -> leaves 3, cursor gets 3)
            val pickupHalf = UiTestHarness.createClickEvent(view, 1, BukkitClickType.RIGHT, InventoryAction.PICKUP_HALF)
            ClickListener.onClick(pickupHalf)
            assertTrue(pickupHalf.isCancelled)
            assertEquals(3, shadowStore[1]?.amount)
            assertEquals(3, playerState.cursor?.amount)
            playerState.cursor = null

            // 6. Shift-click from UI slot 1 back to player inventory
            val shiftOutUi = UiTestHarness.createClickEvent(view, 1, BukkitClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY)
            ClickListener.onClick(shiftOutUi)
            assertTrue(shiftOutUi.isCancelled)
            assertNull(shadowStore[1])

            // 7. Multi-slot drag entering UI is denied
            val multiDrag = UiTestHarness.createDragEvent(
                view,
                ItemStack(Material.DIAMOND, 4),
                ItemStack(Material.DIAMOND, 2),
                DragType.EVEN,
                mapOf(0 to ItemStack(Material.DIAMOND, 1), 1 to ItemStack(Material.DIAMOND, 1))
            )
            ClickListener.onDrag(multiDrag)
            assertTrue(multiDrag.isCancelled)

            // 8. consumeSlots atomically extracts and clears, is idempotent, skips out-of-range
            val consumed = storable.rule.consumeSlots(inv, listOf(0, 1, 99))
            assertEquals(3, consumed.size)
            assertEquals(64, consumed[0]?.amount)
            assertNull(consumed[1])
            assertNull(consumed[2])
            assertNull(shadowStore[0])
            assertNull(storable.rule.consumeSlots(inv, listOf(0))[0])

            // 9. Deprecated Stored compatibility
            @Suppress("DEPRECATION")
            val legacyStored = buildMenu<Stored>("Legacy Stored") { rows(1) }
            assertTrue(MenuHolder.fromInventory(legacyStored) is StorableChestImpl)
        } finally {
            session.context.close()
        }
    }

    @Test
    fun virtualHopperPreservesPlayerSlots() {
        val items = List(36) { ItemStack(Material.STONE, it + 1) }
        val inventory = buildMenu<Hopper>("Hopper") { virtualize(items) } as VirtualInventory
        assertEquals((1..36).toList(), inventory.getStorageItems().map { it.amount })
    }

    @Test
    fun anvilTitleUpdateRebuildsTheTrackedInventory() {
        val menu = AnvilImpl("Before")
        val original = menu.build()
        menu.updateTitle("After")
        assertFalse(menu.isUpdateTitle)
        assertNotSame(original, menu.lastInventory)
        assertEquals(InventoryType.ANVIL, menu.lastInventory.type)
    }

    @Test
    fun titleBeforeBuildDoesNotSuppressFutureCloseEvents() {
        val menu = ChestImpl("Before")
        menu.updateTitle("After")
        assertFalse(menu.isUpdateTitle)
        assertEquals("After", menu.createTitle())
    }

    private fun assertCreationBeforeWrapping(menu: ChestImpl) {
        val created = mutableListOf<Inventory>()
        menu.onInventoryCreate { created.add(it) }
        menu.virtualize()
        val inventory = menu.build() as VirtualInventory
        assertSame(inventory.bukkitInventory, created.single())
        assertSame(inventory, menu.lastInventory)
    }

    @Test
    fun anvilFiresCreationOnceBeforeWrapping() = assertCreationBeforeWrapping(AnvilImpl("Anvil"))

    @Test
    fun hopperFiresCreationOnceBeforeWrapping() = assertCreationBeforeWrapping(HopperImpl("Hopper"))

    @Test
    fun virtualStoragePadsShortListsOnConstructionAndReplacement() {
        val top = UiTestHarness.createMockInventory(null, 9, InventoryType.CHEST)
        val item = ItemStack(Material.DIAMOND)
        val inventory = VirtualInventory(top, listOf(item))
        assertSame(item, inventory.getStorageItem(0))
        assertEquals(36, inventory.getStorageItems().size)
        assertEquals(Material.AIR, inventory.getStorageItem(35).type)
        inventory.setStorageItems(emptyList())
        assertEquals(Material.AIR, inventory.getStorageItem(0).type)
        assertEquals(36, inventory.getStorageItems().size)
        assertNull(VirtualInventory(top).storageContents)
    }

    @Test
    fun testHopperAndAnvilMenusBuildCleanly() {
        // Regression: HopperImpl implements Hopper and handles empty slots without IndexOutOfBoundsException
        val emptyHopper = buildMenu<Hopper>("Empty Hopper") {}
        assertEquals(InventoryType.HOPPER, emptyHopper.type)
        assertEquals(5, emptyHopper.size)

        val mappedHopper = buildMenu<Hopper>("Mapped Hopper") {
            map("A B A")
            set('A', ItemStack(Material.HOPPER))
        }
        assertEquals(Material.HOPPER, mappedHopper.getItem(0)?.type)
        assertNull(mappedHopper.getItem(1))
        assertEquals(Material.HOPPER, mappedHopper.getItem(4)?.type)

        var renamed = ""
        val anvilInv = buildMenu<Anvil>("Rename") {
            map("A  ")
            set('A', ItemStack(Material.NAME_TAG))
            onRename { _, text, _ -> renamed = text }
        }
        assertEquals(InventoryType.ANVIL, anvilInv.type)
        assertEquals(Material.NAME_TAG, anvilInv.getItem(0)?.type)
        val anvilCallback = MenuHolder.fromInventory(anvilInv) as taboolib.module.ui.type.AnvilCallback
        anvilCallback.invoke(UiTestHarness.createMockPlayer("AnvilUser").player, "Hello", anvilInv)
        assertEquals("Hello", renamed)
    }

    @Test
    fun testVirtualAnvilPreservesPlayerStorage() {
        val items = List(36) { ItemStack(Material.STONE, it + 1) }
        val inventory = buildMenu<Anvil>("Search") {
            virtualize(items)
        } as VirtualInventory
        assertEquals((1..36).toList(), inventory.getStorageItems().map { it.amount })
    }

    @Test
    fun testSlotsImmutabilityAndLayoutConstants() {
        assertThrows(UnsupportedOperationException::class.java) { (Slots.CENTER as MutableList<Int>).add(0) }
        assertThrows(UnsupportedOperationException::class.java) { (Slots.BORDER as MutableList<Int>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (Slots.LINE_1 as MutableList<Int>)[0] = 99 }

        assertEquals(28, Slots.CENTER.size)
        assertEquals(26, Slots.BORDER.size)
        assertTrue(Slots.CENTER.intersect(Slots.BORDER.toSet()).isEmpty())
        assertEquals((0..53).toSet(), (Slots.CENTER + Slots.BORDER).toSet())
        assertEquals((0..8).toList(), Slots.LINE_1)
        assertEquals((45..53).toList(), Slots.LINE_6)
    }

    @Test
    fun testInventoryViewProxyDispatchesAllOperations() {
        val playerState = UiTestHarness.createMockPlayer("ViewUser")
        val top = UiTestHarness.createMockInventory(null, 27, InventoryType.CHEST)
        val bottom = playerState.playerInventory
        val view = UiTestHarness.createMockView(playerState.player, top, bottom, "Proxy Title")

        assertSame(top, InventoryViewProxy.getTopInventory(view))
        assertSame(bottom, InventoryViewProxy.getBottomInventory(view))
        assertEquals("Proxy Title", InventoryViewProxy.getTitle(view))
        assertSame(top, InventoryViewProxy.getInventory(view, 0))
        assertSame(bottom, InventoryViewProxy.getInventory(view, 27))
        assertNull(InventoryViewProxy.getInventory(view, -1))
        assertEquals(InventoryType.SlotType.CONTAINER, InventoryViewProxy.getSlotType(view, 5))
        assertEquals(InventoryType.SlotType.OUTSIDE, InventoryViewProxy.getSlotType(view, -999))

        assertNull(InventoryViewProxy.getCursor(view))
        val sword = ItemStack(Material.DIAMOND_SWORD)
        InventoryViewProxy.setCursor(view, sword)
        assertSame(sword, InventoryViewProxy.getCursor(view))
    }

    @Test
    fun testClickEventLockSlotsBlocksClickDragCollectAndShiftMove() {
        val playerState = UiTestHarness.createMockPlayer("Locker")
        val inv = buildMenu<Chest>("LockSlots") {
            rows(1)
            onClick(lock = false) {
                // Only slots 0 and 1 are unlocked (reverse = true)
                it.lockSlots(listOf(0, 1), reverse = true)
            }
        }
        val view = playerState.player.openInventory(inv)!!

        // Clicking unlocked slot 0 is allowed
        val click0 = UiTestHarness.createClickEvent(view, 0)
        ClickListener.onClick(click0)
        assertFalse(click0.isCancelled)

        // Clicking locked slot 2 is cancelled
        val click2 = UiTestHarness.createClickEvent(view, 2)
        ClickListener.onClick(click2)
        assertTrue(click2.isCancelled)

        // Drag spanning locked slot 2 is cancelled; drag solely in 0..1 is allowed
        val dragAllowed = UiTestHarness.createDragEvent(
            view,
            ItemStack(Material.STONE, 2),
            null,
            DragType.EVEN,
            mapOf(0 to ItemStack(Material.STONE, 1), 1 to ItemStack(Material.STONE, 1))
        )
        ClickListener.onDrag(dragAllowed)
        assertFalse(dragAllowed.isCancelled)

        val dragBlocked = UiTestHarness.createDragEvent(
            view,
            ItemStack(Material.STONE, 2),
            null,
            DragType.EVEN,
            mapOf(1 to ItemStack(Material.STONE, 1), 2 to ItemStack(Material.STONE, 1))
        )
        ClickListener.onDrag(dragBlocked)
        assertTrue(dragBlocked.isCancelled)

        // Shift-click from bottom when slots 0..1 are full would spill into locked slot 2 -> cancelled
        inv.setItem(0, ItemStack(Material.STONE, 64))
        inv.setItem(1, ItemStack(Material.STONE, 64))
        playerState.playerInventory.setItem(9, ItemStack(Material.DIAMOND, 1))
        val shiftBlocked = UiTestHarness.createClickEvent(
            view,
            inv.size, // bottom slot 9
            BukkitClickType.SHIFT_LEFT,
            InventoryAction.MOVE_TO_OTHER_INVENTORY
        )
        ClickListener.onClick(shiftBlocked)
        assertTrue(shiftBlocked.isCancelled)
    }
}

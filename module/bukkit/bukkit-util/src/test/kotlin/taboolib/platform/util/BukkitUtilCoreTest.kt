package taboolib.platform.util

import org.bukkit.Color
import org.bukkit.Material
import org.bukkit.enchantments.Enchantment
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.ItemFlag
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.EnchantmentStorageMeta
import org.bukkit.inventory.meta.LeatherArmorMeta
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.library.xseries.XMaterial
import taboolib.module.ui.ItemStacker
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class BukkitUtilCoreTest {

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        UtilTestHarness.installMockServer()
        resetSessionLifecycle()
    }

    @AfterEach
    fun tearDown() {
        resetSessionLifecycle()
    }

    private fun resetSessionLifecycle() {
        PlayerSessionLifecycle.maps.toList().forEach { it.close() }
        PlayerSessionLifecycle.epochs.clear()
    }

    private fun fireJoin(player: org.bukkit.entity.Player) {
        val m = PlayerSessionLifecycle::class.java.getDeclaredMethod("onJoin", PlayerJoinEvent::class.java)
        m.isAccessible = true
        m.invoke(PlayerSessionLifecycle, PlayerJoinEvent(player, ""))
    }

    private fun fireQuit(player: org.bukkit.entity.Player) {
        val m = PlayerSessionLifecycle::class.java.getDeclaredMethod("onQuit", PlayerQuitEvent::class.java)
        m.isAccessible = true
        m.invoke(PlayerSessionLifecycle, PlayerQuitEvent(player, ""))
    }

    private fun fireSweep() {
        val m = PlayerSessionLifecycle::class.java.getDeclaredMethod("sweepPending")
        m.isAccessible = true
        m.invoke(PlayerSessionLifecycle)
    }

    @Test
    fun testInventoryHasCountTakeAndCheckItemBoundaries() {
        val inv = UtilTestHarness.createMockInventory(27)
        val diamond = ItemStack(Material.DIAMOND, 1)
        val stone = ItemStack(Material.STONE, 1)

        inv.setItem(0, ItemStack(Material.DIAMOND, 3))
        inv.setItem(4, ItemStack(Material.STONE, 10))
        inv.setItem(7, ItemStack(Material.DIAMOND, 5))

        // countItem & hasItem
        assertEquals(8, inv.countItem { it.type == Material.DIAMOND })
        assertEquals(10, inv.countItem { it.type == Material.STONE })
        assertEquals(0, inv.countItem { it.type == Material.EMERALD })
        assertTrue(inv.hasItem(8) { it.type == Material.DIAMOND })
        assertFalse(inv.hasItem(9) { it.type == Material.DIAMOND })

        // checkItem: insufficient amount with remove=true must NOT remove anything
        assertFalse(inv.checkItem(diamond, amount = 9, remove = true))
        assertEquals(8, inv.countItem { it.type == Material.DIAMOND })

        // checkItem: air throws IllegalStateException
        assertThrows(IllegalStateException::class.java) {
            inv.checkItem(ItemStack(Material.AIR), amount = 1)
        }

        // takeItem spanning two stacks (3 from slot 0 + 2 from slot 7 -> leaves 3 in slot 7)
        val taken = mutableListOf<ItemStack>()
        assertTrue(inv.takeItem(5, taken) { it.type == Material.DIAMOND })
        assertEquals(2, taken.size)
        assertEquals(3, taken[0].amount)
        assertEquals(2, taken[1].amount)
        assertNull(inv.getItem(0))
        assertEquals(3, inv.getItem(7)?.amount)

        // checkItem with remove=true consumes exact remaining 3
        assertTrue(inv.checkItem(diamond, amount = 3, remove = true))
        assertEquals(0, inv.countItem { it.type == Material.DIAMOND })
        assertNull(inv.getItem(7))

        // takeItem when none matched returns false
        assertFalse(inv.takeItem(1) { it.type == Material.DIAMOND })
        // unrelated stack untouched
        assertTrue(inv.checkItem(stone, amount = 10, remove = false))
    }

    @Test
    fun testGiveItemPreservesAmountDropsOverflowAndGetEmptySlotCalculation() {
        // mutateOnAddItem=true simulates CraftInventory.addItem mutating the input ItemStack's amount
        val playerState = UtilTestHarness.createMockPlayer("Giver", mutateOnAddItem = true)
        val player = playerState.player

        // Fill 35 of 36 storage slots with stone, leaving 1 storage slot empty (plus 5 empty equipment slots)
        for (i in 0 until 35) {
            player.inventory.setItem(i, ItemStack(Material.STONE, 64))
        }
        assertEquals(6, player.getEmptySlot(hasEquipment = false, isItemAmount = false))
        assertEquals(1, player.getEmptySlot(hasEquipment = true, isItemAmount = false))
        assertEquals(64, player.getEmptySlot(hasEquipment = true, isItemAmount = true))

        // Put armor in helmet slot -> still 1 storage slot empty
        player.inventory.helmet = ItemStack(Material.DIAMOND_HELMET)
        assertEquals(1, player.getEmptySlot(hasEquipment = true, isItemAmount = false))

        // giveItem with repeat = 2 of 40 diamonds:
        // First 40 fills slot 35; second 40 adds 24 into slot 35 (reaching 64) and drops 16 overflow!
        // Input item.amount must be preserved as 40 after repeat.
        val gift = ItemStack(Material.DIAMOND, 40)
        player.giveItem(gift, repeat = 2)
        assertEquals(40, gift.amount, "giveItem must restore original ItemStack amount")
        assertEquals(64, player.inventory.getItem(35)?.amount)
        assertEquals(1, playerState.droppedItems.size)
        assertEquals(16, playerState.droppedItems[0].amount)

        // giveItem ignores null and AIR
        player.giveItem(null)
        player.giveItem(ItemStack(Material.AIR))
        assertEquals(1, playerState.droppedItems.size)
    }

    @Test
    fun testItemStackerMergeAndChestToPlayerPlacement() {
        val playerInv = UtilTestHarness.createMockPlayerInventory()
        playerInv.setItem(0, ItemStack(Material.DIAMOND, 60))
        playerInv.setItem(1, ItemStack(Material.DIAMOND, 60))

        // Merge 10 diamonds ignoring slot 0 -> puts 4 into slot 1, leaving 6 unmerged
        val res = ItemStacker.MINECRAFT.addItemAndMerge(ItemStack(Material.DIAMOND, 10), playerInv, listOf(0))
        assertTrue(res.isChanged)
        assertEquals(6, res.countOut)
        assertEquals(60, playerInv.getItem(0)?.amount)
        assertEquals(64, playerInv.getItem(1)?.amount)

        // addItemFromChestToPlayer places into hotbar 8..0 first, then main 35..9
        val freshInv = UtilTestHarness.createMockPlayerInventory()
        val stack = ItemStack(Material.IRON_INGOT, 100)
        assertTrue(ItemStacker.MINECRAFT.addItemFromChestToPlayer(stack, freshInv))
        assertEquals(0, stack.amount)
        assertEquals(64, freshInv.getItem(8)?.amount)
        assertEquals(36, freshInv.getItem(7)?.amount)
    }

    @Test
    fun testItemBuilderAndItemModifierCoreLogic() {
        // isAir / isNotAir (nullable Material? invokes TabooLib's ItemModifierKt.isAir extension)
        assertTrue((null as Material?).isAir())
        assertTrue((Material.AIR as Material?).isAir())
        assertTrue((Material.CAVE_AIR as Material?).isAir())
        assertTrue((Material.VOID_AIR as Material?).isAir())
        assertTrue((Material.DIAMOND as Material?).isNotAir())
        assertTrue(XMaterial.AIR.isAir)
        assertTrue(XMaterial.VOID_AIR.isAir)
        assertFalse(XMaterial.DIAMOND.isAir)
        assertTrue((null as ItemStack?).isAir())
        assertTrue(ItemStack(Material.AIR).isAir)

        // buildItem with name, lore, flags, enchants, colored, unbreakable, customModelData, finishing
        var finishingRan = false
        val sword = buildItem(Material.DIAMOND_SWORD) {
            amount = 2
            name = "&aExcalibur"
            lore += "&7Line 1"
            lore += "&7Line 2"
            shiny()
            isUnbreakable = true
            customModelData = 42
            colored()
            finishing = { finishingRan = true }
        }
        assertTrue(finishingRan)
        assertEquals(2, sword.amount)
        assertTrue(sword.hasName("Excalibur"))
        assertTrue(sword.itemMeta!!.displayName.contains("§a"))
        assertTrue(sword.hasLore("Line 1"))
        assertTrue(sword.itemMeta!!.hasItemFlag(ItemFlag.HIDE_ENCHANTS))
        assertEquals(1, sword.itemMeta!!.enchants[Enchantment.LURE])
        assertTrue(sword.itemMeta!!.isUnbreakable)
        assertEquals(42, sword.itemMeta!!.customModelData)

        // replaceName & replaceLore & modifyLore
        sword.replaceName("Excalibur", "Durandal")
        sword.replaceLore(mapOf("Line 1" to "Power", "Line 2" to "Speed"))
        sword.modifyLore { add("Extra") }
        assertTrue(sword.hasName("Durandal"))
        assertTrue(sword.hasLore("Power"))
        assertTrue(sword.hasLore("Speed"))
        assertTrue(sword.hasLore("Extra"))

        // Copy constructor buildItem(existingItem)
        val copied = buildItem(sword) { amount = 1 }
        assertEquals(1, copied.amount)
        assertEquals(sword.itemMeta!!.displayName, copied.itemMeta!!.displayName)

        // Special metas: LeatherArmorMeta & EnchantmentStorageMeta
        val armor = buildItem(Material.LEATHER_CHESTPLATE) { color = Color.RED }
        assertEquals(Color.RED, (armor.itemMeta as LeatherArmorMeta).color)

        val book = buildItem(Material.ENCHANTED_BOOK) { enchants[Enchantment.LURE] = 3 }
        assertEquals(3, (book.itemMeta as EnchantmentStorageMeta).storedEnchants[Enchantment.LURE])

        // modifyMeta on AIR throws
        assertThrows(IllegalStateException::class.java) {
            ItemStack(Material.AIR).modifyLore { add("fail") }
        }
    }

    @Test
    fun testPlayerSessionMapCrudQuitCleanupManualReleaseAndMultiPluginIsolation() {
        val sessionA = UtilTestHarness.createPluginSession("SessionPluginA", tempDir)
        val sessionB = UtilTestHarness.createPluginSession("SessionPluginB", tempDir)
        try {
            val closedCount = AtomicInteger(0)
            class ClosableState(val label: String) : PlayerSessionClosable {
                override fun onSessionRemove(uuid: UUID) {
                    closedCount.incrementAndGet()
                }
            }

            val mapA = PlayerSessionMap<ClosableState>(defaultFactory = { ClosableState("defaultA") }, context = sessionA.context)
            val mapB = PlayerSessionMap<ClosableState>(defaultFactory = { ClosableState("defaultB") }, context = sessionB.context)
            val manualMap = PlayerSessionMap<ClosableState>(manualRelease = true, context = sessionB.context)

            val p1 = UtilTestHarness.createMockPlayer("P1")
            // Offline player returns null on set/get/getOrCreate
            assertNull(mapA.set(p1.player, ClosableState("offline")))
            assertNull(mapA.getOrCreate(p1.player))

            // Join establishes epoch
            fireJoin(p1.player)
            val createdA = mapA.getOrCreate(p1.player)
            val createdB = mapB.getOrCreate(p1.player)
            manualMap[p1.player] = ClosableState("manual")
            assertEquals("defaultA", createdA?.label)
            assertEquals("defaultB", createdB?.label)
            assertTrue(mapA.contains(p1.player))
            assertEquals(1, mapA.size())
            assertEquals(listOf(p1.uuid), mapA.keys().toList())
            assertEquals(listOf(createdA), mapA.values().toList())

            // Replacing invokes removal callback on old value
            val replaced = mapA.set(p1.player, ClosableState("updatedA"))
            assertSame(createdA, replaced)
            assertEquals(1, closedCount.get())

            // Unloading Plugin A closes ONLY mapA; PlayerSessionLifecycle keeps epochs alive for mapB!
            sessionA.context.close()
            assertEquals(2, closedCount.get(), "mapA.close() must invoke removal callback on its entries")
            assertFalse(PlayerSessionLifecycle.maps.contains(mapA))
            assertTrue(PlayerSessionLifecycle.maps.contains(mapB))
            assertEquals("defaultB", mapB[p1.player]?.label, "PluginB's PlayerSessionMap must stay intact after PluginA unload")

            // PlayerQuitEvent invalidates mapB (invoking callback) but NOT manualMap
            fireQuit(p1.player)
            assertNull(mapB[p1.player])
            assertEquals(0, mapB.size())
            assertEquals(3, closedCount.get(), "Quit must invalidate mapB but not manualMap")
            assertEquals("manual", manualMap.unsafeGet(p1.player)?.label)

            // sweepPending physically cleans invalidated store entries without re-invoking callback
            fireSweep()
            assertNull(mapB.unsafeGet(p1.player))
            assertEquals(3, closedCount.get())

            // Re-join creates fresh session in mapB
            fireJoin(p1.player)
            val rejoined = mapB.getOrCreate(p1.player) { ClosableState("rejoined") }
            assertEquals("rejoined", rejoined?.label)

            // Closing last plugin (B) unregisters all remaining maps and clears global epoch/online tables
            sessionB.context.close()
            assertTrue(PlayerSessionLifecycle.maps.isEmpty())
            assertTrue(PlayerSessionLifecycle.epochs.isEmpty())
        } finally {
            runCatching { sessionA.context.close() }
            runCatching { sessionB.context.close() }
        }
    }

    @Test
    fun testBukkitEventMovementHelpersAndMoveDirection() {
        val pState = UtilTestHarness.createMockPlayer("Walker")
        val p = pState.player
        // yaw = 0 faces +Z, right is -X in Minecraft coordinate system (sin(0)=0, cos(0)=1 -> dir=(0,0,1), right=(-1,0,0))
        val from = org.bukkit.Location(pState.world, 0.0, 64.0, 0.0, 0f, 0f)

        val noMove = org.bukkit.event.player.PlayerMoveEvent(p, from, from.clone())
        assertFalse(noMove.isMovement())
        assertFalse(noMove.isBlockMovement())
        assertFalse(noMove.isVerticalMovement())
        assertTrue(noMove.moveDirection().isEmpty())

        val verticalOnly = org.bukkit.event.player.PlayerMoveEvent(p, from, from.clone().add(0.0, 0.5, 0.0))
        assertFalse(verticalOnly.isMovement())
        assertTrue(verticalOnly.isVerticalMovement())

        val forward = org.bukkit.event.player.PlayerMoveEvent(p, from, from.clone().add(0.0, 0.0, 1.0))
        assertTrue(forward.isMovement())
        assertTrue(forward.isBlockMovement())
        assertEquals(listOf(MoveDirection.FORWARD), forward.moveDirection())

        val backward = org.bukkit.event.player.PlayerMoveEvent(p, from, from.clone().add(0.0, 0.0, -1.0))
        assertEquals(listOf(MoveDirection.BACKWARD), backward.moveDirection())

        val right = org.bukkit.event.player.PlayerMoveEvent(p, from, from.clone().add(-1.0, 0.0, 0.0))
        assertEquals(listOf(MoveDirection.RIGHT), right.moveDirection())

        val left = org.bukkit.event.player.PlayerMoveEvent(p, from, from.clone().add(1.0, 0.0, 0.0))
        assertEquals(listOf(MoveDirection.LEFT), left.moveDirection())
    }
}

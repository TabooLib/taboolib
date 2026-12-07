package com.probe.bukkit.module

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemFlag
import org.bukkit.inventory.ItemStack
import taboolib.library.xseries.XEnchantment
import taboolib.library.xseries.XMaterial
import taboolib.library.xseries.XPotion
import taboolib.library.xseries.XSound
import taboolib.module.navigation.NodeEntity
import taboolib.module.navigation.createPathfinder
import taboolib.module.ui.MenuHolder
import taboolib.module.ui.buildMenu
import taboolib.module.ui.type.PageableChest
import taboolib.module.ui.type.impl.PageableChestImpl
import taboolib.platform.util.buildItem
import taboolib.platform.util.deserializeToItemStack
import taboolib.platform.util.serializeToByteArray
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertFalse
import taboolib.verification.probe.LiveAssert.assertNotNull
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite
import java.lang.reflect.Proxy
import java.util.UUID

@LiveTestSuite("module.bukkit.util_ui_nav_xseries", order = 130)
object BukkitUtilUiXSeriesLiveSuite : LiveSuite {

    private fun fakePlayer(): Player {
        val uuid = UUID.randomUUID()
        return Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getName" -> "ProbeViewer"
                "getUniqueId" -> uuid
                "isOnline" -> true
                "getServer" -> Bukkit.getServer()
                "toString" -> "ProbeViewer"
                "hashCode" -> uuid.hashCode()
                "equals" -> false
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    else -> null
                }
            }
        } as Player
    }

    @LiveCase("XSeries resolves real Bukkit types and bukkit-util ItemStack byte serialization roundtrips meta, lore, and enchants")
    fun xSeriesAndItemSerializationRoundtrip() {
        assertEquals(Material.DIAMOND_SWORD, assertNotNull(XMaterial.DIAMOND_SWORD.parseItem()).type)
        assertTrue(XSound.ENTITY_EXPERIENCE_ORB_PICKUP.isSupported)
        assertTrue(XPotion.SPEED.isSupported)

        val unbreaking = assertNotNull(XEnchantment.UNBREAKING.get(), "XEnchantment.UNBREAKING must resolve")
        val item = buildItem(XMaterial.DIAMOND_SWORD) {
            amount = 1
            name = "Probe Blade"
            lore += listOf("Tier III", "Soulbound")
            enchants[unbreaking] = 3
            flags += ItemFlag.HIDE_ENCHANTS
        }
        val bytes = item.serializeToByteArray(zipped = true)
        assertTrue(bytes.isNotEmpty())
        val restored = bytes.deserializeToItemStack(zipped = true)
        assertEquals(Material.DIAMOND_SWORD, restored.type)
        assertEquals("Probe Blade", restored.itemMeta?.displayName)
        assertEquals(listOf("Tier III", "Soulbound"), restored.itemMeta?.lore)
        assertEquals(3, restored.getEnchantmentLevel(unbreaking))
        assertTrue(restored.itemMeta?.hasItemFlag(ItemFlag.HIDE_ENCHANTS) == true)
    }

    @LiveCase("bukkit-ui PageableChest paginates 12 elements across 2 pages and builds accurate MenuHolder slots")
    fun pageableChestPagination() {
        val viewer = fakePlayer()
        val data = (1..12).map { "Item-$it" }

        fun buildPage(pageIndex: Int): Pair<PageableChestImpl<String>, org.bukkit.inventory.Inventory> {
            val inv = buildMenu<PageableChest<String>>("Paged Probe") {
                rows(3)
                map(
                    "#########",
                    "#AAAAAAA#",
                    "#########",
                )
                set('#', ItemStack(Material.GLASS_PANE))
                slotsBy('A')
                elements { data }
                page(pageIndex)
                onGenerate { _, element, _, _ ->
                    buildItem(XMaterial.PAPER) { name = element }
                }
            }
            val holder = assertNotNull(inv.holder as? MenuHolder, "Inventory holder must be TabooLib MenuHolder")
            val menu = holder.menu as PageableChestImpl<String>
            menu.buildCallback(viewer, inv)
            menu.finalBuildCallback(viewer, inv)
            return menu to inv
        }

        val (menu0, inv0) = buildPage(0)
        assertEquals(27, inv0.size)
        assertTrue(menu0.hasNextPage(), "Page 0 of 12 items (7/page) must have next page")
        assertFalse(menu0.hasPreviousPage(), "Page 0 must not have previous page")
        assertEquals("Item-1", inv0.getItem(10)?.itemMeta?.displayName)
        assertEquals("Item-7", inv0.getItem(16)?.itemMeta?.displayName)

        val (menu1, inv1) = buildPage(1)
        assertFalse(menu1.hasNextPage(), "Page 1 of 12 items (7/page) must be last page")
        assertTrue(menu1.hasPreviousPage(), "Page 1 must have previous page")
        assertEquals("Item-8", inv1.getItem(10)?.itemMeta?.displayName)
        assertEquals("Item-12", inv1.getItem(14)?.itemMeta?.displayName)
        assertEquals(null, inv1.getItem(15), "Trailing slot on partial page must stay empty")
    }

    @LiveCase("bukkit-navigation A* PathFinder routes around a real 3-block stone wall in live World")
    fun navigationPathfinderRoutesAroundWall() {
        val world = Bukkit.getWorlds().first()
        val baseX = 48
        val baseY = 70
        val baseZ = 48

        // 构造 9x9 石头地板 + 2 格净空，并在中线放置一堵 3 格宽、2 格高的石墙障碍
        val saved = HashMap<Triple<Int, Int, Int>, Material>()
        fun setBlock(x: Int, y: Int, z: Int, mat: Material) {
            val key = Triple(x, y, z)
            if (key !in saved) saved[key] = world.getBlockAt(x, y, z).type
            world.getBlockAt(x, y, z).type = mat
        }

        try {
            for (dx in -4..4) {
                for (dz in -4..4) {
                    setBlock(baseX + dx, baseY - 1, baseZ + dz, Material.STONE)
                    setBlock(baseX + dx, baseY, baseZ + dz, Material.AIR)
                    setBlock(baseX + dx, baseY + 1, baseZ + dz, Material.AIR)
                    setBlock(baseX + dx, baseY + 2, baseZ + dz, Material.AIR)
                }
            }
            val wallBlocks = HashSet<Pair<Int, Int>>()
            for (dz in -1..1) {
                setBlock(baseX, baseY, baseZ + dz, Material.COBBLESTONE)
                setBlock(baseX, baseY + 1, baseZ + dz, Material.COBBLESTONE)
                wallBlocks += baseX to (baseZ + dz)
            }

            val start = Location(world, baseX - 3 + 0.5, baseY.toDouble(), baseZ + 0.5)
            val goal = Location(world, baseX + 3 + 0.5, baseY.toDouble(), baseZ + 0.5)
            val path = createPathfinder(NodeEntity(start, height = 1.8, width = 0.6)).findPath(goal, 16f)
            assertNotNull(path, "PathFinder must find a valid route around the 3-block wall")
            assertTrue(path!!.nodes.size >= 6) {
                "Detour path around 3-block wall should have >=6 nodes, got ${path.nodes.size}"
            }
            for (node in path.nodes) {
                assertFalse((node.x to node.z) in wallBlocks) {
                    "Path node (${node.x}, ${node.y}, ${node.z}) illegally passed through cobblestone wall!"
                }
            }
            val last = path.nodes.last()
            assertTrue(kotlin.math.abs(last.x - (baseX + 3)) <= 1 && kotlin.math.abs(last.z - baseZ) <= 1) {
                "Path did not reach goal (${baseX + 3}, $baseY, $baseZ), ended at (${last.x}, ${last.y}, ${last.z})"
            }
        } finally {
            saved.forEach { (pos, mat) ->
                world.getBlockAt(pos.first, pos.second, pos.third).type = mat
            }
        }
    }
}

package com.probe.bukkit.module

import org.bukkit.Bukkit
import org.bukkit.Material
import taboolib.common.util.Location
import taboolib.module.effect.createCircle
import taboolib.module.effect.createLine
import taboolib.module.multiblocks.BlockPos
import taboolib.module.multiblocks.DenseMultiblock
import taboolib.module.multiblocks.MultiblockRotation
import taboolib.module.multiblocks.StringStateMatcher
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertNotNull
import taboolib.verification.probe.LiveAssert.assertNull
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite
import kotlin.math.abs
import kotlin.math.hypot

@LiveTestSuite("module.minecraft.effect_multiblocks", order = 125)
object EffectAndMultiblocksLiveSuite : LiveSuite {

    @LiveCase("minecraft-multiblocks validates real world 3D block pattern across rotations and rejects mutated structures")
    fun denseMultiblockWorldValidation() {
        val world = Bukkit.getWorlds().first()
        val anchor = BlockPos(32, 80, 32)

        // 非对称 L 型底座（锚点 '0' 为金块，东侧为铁块、南侧为绿宝石块，保证旋转可区分）
        val goldMatcher = StringStateMatcher.parse("gold_block")
        val ironMatcher = StringStateMatcher.parse("iron_block")
        val emeraldMatcher = StringStateMatcher.parse("emerald_block")
        val multiblock = DenseMultiblock(
            pattern = arrayOf(
                arrayOf(
                    "0I",
                    "G ",
                ),
            ),
            mapping = mapOf(
                '0' to goldMatcher,
                'I' to ironMatcher,
                'G' to emeraldMatcher,
            ),
        )

        val positions = listOf(
            anchor,
            BlockPos(anchor.x + 1, anchor.y, anchor.z),
            BlockPos(anchor.x, anchor.y, anchor.z + 1),
            BlockPos(anchor.x - 1, anchor.y, anchor.z),
            BlockPos(anchor.x, anchor.y, anchor.z - 1),
        )
        val saved = positions.associateWith { world.getBlockAt(it.x, it.y, it.z).type }
        try {
            // 1. 按 NONE 方向放置真实方块
            positions.forEach { world.getBlockAt(it.x, it.y, it.z).type = Material.AIR }
            world.getBlockAt(anchor.x, anchor.y, anchor.z).type = Material.GOLD_BLOCK
            world.getBlockAt(anchor.x + 1, anchor.y, anchor.z).type = Material.IRON_BLOCK
            world.getBlockAt(anchor.x, anchor.y, anchor.z + 1).type = Material.EMERALD_BLOCK

            assertEquals(MultiblockRotation.NONE, multiblock.validate(world, anchor))

            // 2. 破坏其中一块方块，结构校验必须立即失效
            world.getBlockAt(anchor.x + 1, anchor.y, anchor.z).type = Material.STONE
            assertNull(multiblock.validate(world, anchor), "Corrupted multiblock must return null")

            // 3. 顺时针旋转 90° 放置，必须识别出精确的 CLOCKWISE_90 旋转匹配
            positions.forEach { world.getBlockAt(it.x, it.y, it.z).type = Material.AIR }
            for (sim in multiblock.simulate(anchor, MultiblockRotation.CLOCKWISE_90)) {
                val p = sim.worldPosition
                val mat = when {
                    sim.stateMatcher === goldMatcher -> Material.GOLD_BLOCK
                    sim.stateMatcher === ironMatcher -> Material.IRON_BLOCK
                    sim.stateMatcher === emeraldMatcher -> Material.EMERALD_BLOCK
                    else -> Material.AIR
                }
                if (mat != Material.AIR) {
                    world.getBlockAt(p.x, p.y, p.z).type = mat
                }
            }
            val matched = assertNotNull(
                multiblock.validate(world, anchor),
                "Rotated 90-degree multiblock must validate",
            )
            assertEquals(MultiblockRotation.CLOCKWISE_90, matched)
        } finally {
            saved.forEach { (pos, mat) ->
                world.getBlockAt(pos.x, pos.y, pos.z).type = mat
            }
        }
    }

    @LiveCase("minecraft-effect Circle and Line emit geometrically accurate coordinates in world space")
    fun effectGeometryAccuracy() {
        val origin = Location("world", 10.0, 64.0, -20.0)
        val circlePoints = ArrayList<Location>()
        createCircle(origin, radius = 3.5, step = 15.0) { circlePoints += it }.show()
        assertTrue(circlePoints.size >= 20) { "Expected >=20 circle points, got ${circlePoints.size}" }
        for (p in circlePoints) {
            val r = hypot(p.x - origin.x, p.z - origin.z)
            assertTrue(abs(r - 3.5) < 1e-4) { "Circle point ($p) deviates from radius 3.5 (actual=$r)" }
            assertTrue(abs(p.y - origin.y) < 1e-4) { "Circle point Y drifted: ${p.y}" }
        }

        val start = Location("world", 0.0, 70.0, 0.0)
        val end = Location("world", 6.0, 70.0, 8.0) // length = 10.0
        val linePoints = ArrayList<Location>()
        createLine(start, end, step = 2.0) { linePoints += it }.show()
        assertTrue(linePoints.size >= 5) { "Expected >=5 line points for length 10 step 2, got ${linePoints.size}" }
        // 每点必须共线（x/6 == z/8）
        for (p in linePoints) {
            assertTrue(abs(p.x * 8.0 - p.z * 6.0) < 1e-4) { "Line point ($p) not collinear with (0,0)->(6,8)" }
        }
    }
}

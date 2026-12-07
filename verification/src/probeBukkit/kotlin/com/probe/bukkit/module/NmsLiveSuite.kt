package com.probe.bukkit.module

import com.probe.shared.SharedNmsProxy
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.MapMeta
import org.tabooproject.reflex.Reflex
import taboolib.common.Test
import taboolib.common.light.LightPluginRuntime
import taboolib.module.ai.test.TestSimpleAi
import taboolib.module.nms.ItemTag
import taboolib.module.nms.ItemTagData
import taboolib.module.nms.ItemTagList
import taboolib.module.nms.MinecraftVersion
import taboolib.module.nms.ProtocolHandler
import taboolib.module.nms.buildMap
import taboolib.module.nms.getItemTag
import taboolib.module.nms.remap.RemapReflex
import taboolib.module.nms.setItemTag
import taboolib.module.nms.test.TestDataSerializer
import taboolib.module.nms.test.TestMinecraftLanguage
import taboolib.module.nms.test.TestNMS
import taboolib.module.nms.test.TestNMSBundle
import taboolib.module.nms.test.TestNMSEntity
import taboolib.module.nms.test.TestNMSItemRaw
import taboolib.module.nms.test.TestNMSParticle
import taboolib.module.nms.test.TestNMSSign
import taboolib.module.nms.test.TestNMSTag
import taboolib.module.nms.test.TestNMSTranslate
import taboolib.module.nms.test.TestTellrawJson
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertNotEquals
import taboolib.verification.probe.LiveAssert.assertNotNull
import taboolib.verification.probe.LiveAssert.assertNull
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite
import java.awt.Color
import java.awt.image.BufferedImage

@LiveTestSuite("module.bukkit.nms", order = 140)
object NmsLiveSuite : LiveSuite {

    private fun assertTabooTestPasses(label: String, results: List<Test.Result>) {
        assertTrue(results.isNotEmpty(), "$label returned 0 test results")
        val failures = results.filterIsInstance<Test.Failure>()
        assertTrue(failures.isEmpty()) {
            "$label had ${failures.size}/${results.size} failure(s):\n" +
                failures.joinToString("\n") { "  - ${it.reason}" }
        }
    }

    @LiveCase("bukkit-nms passes core TestNMS suite (server, obcClass, nmsClass, mapping, RemapHelper, nmsProxy, Reflex)")
    fun coreNmsSuite() {
        assertTabooTestPasses("TestNMS", TestNMS.check())
    }

    @LiveCase("bukkit-nms-stable passes TestNMSBundle (1.19.4+ round-trip / <1.19.4 unsupported)")
    fun nmsBundleSuite() {
        assertTabooTestPasses("TestNMSBundle", TestNMSBundle.check())
    }

    @LiveCase("bukkit-nms passes TestMinecraftLanguage loaded locales and default stone key")
    fun minecraftLanguageSuite() {
        assertTabooTestPasses("TestMinecraftLanguage", TestMinecraftLanguage.check())
    }

    @LiveCase("roundtrips complex nested ItemTag (compound, list, byte/int arrays, key deletion) on real ItemStack")
    fun complexItemTagRoundtrip() {
        assertTrue(MinecraftVersion.versionId >= 11200) { "Unexpected versionId=${MinecraftVersion.versionId}" }

        val base = ItemStack(Material.DIAMOND_SWORD)
        val tag = base.getItemTag()
        val nested = ItemTag().apply {
            put("owner", ItemTagData("steve"))
            put("level", ItemTagData(99L))
            put("raw_bytes", ItemTagData(byteArrayOf(1, 2, -128, 127)))
            put("raw_ints", ItemTagData(intArrayOf(-1, 0, 42, Int.MAX_VALUE)))
            put("list", ItemTagList.of("alpha", "beta", "gamma"))
        }
        tag["probe_nested"] = nested
        tag["probe_to_delete"] = ItemTagData("temp")
        val saved = base.setItemTag(tag)

        val read1 = saved.getItemTag()
        val n1 = assertNotNull(read1["probe_nested"]?.asCompound(), "Nested compound lost on roundtrip")
        assertEquals("steve", n1["owner"]?.asString())
        assertEquals(99L, n1["level"]?.asLong())
        assertTrue(byteArrayOf(1, 2, -128, 127).contentEquals(n1["raw_bytes"]?.asByteArray() ?: byteArrayOf()))
        assertTrue(intArrayOf(-1, 0, 42, Int.MAX_VALUE).contentEquals(n1["raw_ints"]?.asIntArray() ?: intArrayOf()))
        assertEquals(listOf("alpha", "beta", "gamma"), n1["list"]?.asList()?.map { it.asString() })
        assertEquals("temp", read1["probe_to_delete"]?.asString())

        // 删除键后重新写回，验证删除操作在 1.20.5+ DataComponent 与旧版 NBT 均持久化生效
        read1.remove("probe_to_delete")
        val afterDelete = saved.setItemTag(read1).getItemTag()
        assertNull(afterDelete["probe_to_delete"], "Removed ItemTag key must not reappear after setItemTag")
        assertEquals("steve", afterDelete["probe_nested"]?.asCompound()?.get("owner")?.asString())
    }

    @LiveCase("bukkit-nms-tag passes full TestNMSTag suite (primitives, deep ops, clone, serializer, ItemTagReader, canBreak/canPlaceOn, minecraftJson)")
    fun nmsTagSuite() {
        assertTabooTestPasses("TestNMSTag", TestNMSTag.check())
    }

    @LiveCase("bukkit-nms-tag passes TestTellrawJson toNMSKeyAndItemData round-trip")
    fun nmsTellrawJsonSuite() {
        assertTabooTestPasses("TestTellrawJson", TestTellrawJson.check())
    }

    @LiveCase("bukkit-nms-data-serializer passes full TestDataSerializer binary protocol suite on real server")
    fun nmsDataSerializerSuite() {
        assertTabooTestPasses("TestDataSerializer", TestDataSerializer.check())
    }

    @LiveCase("bukkit-nms-stable passes TestNMSItemRaw component displayName & lore mutation on real server")
    fun nmsItemRawSuite() {
        assertTabooTestPasses("TestNMSItemRaw", TestNMSItemRaw.check())
    }

    @LiveCase("bukkit-nms-stable passes TestNMSTranslate i18n key resolution for items, enchants, potions, and spawned entities")
    fun nmsTranslateSuite() {
        assertTabooTestPasses("TestNMSTranslate", TestNMSTranslate.check())
    }

    @LiveCase("bukkit-nms-stable passes TestNMSEntity spawnEntity pre-spawn consumer and entity language key")
    fun nmsEntitySuite() {
        assertTabooTestPasses("TestNMSEntity", TestNMSEntity.check())
    }

    @LiveCase("bukkit-nms-stable passes TestNMSParticle createPacket and BlockData particle packet creation")
    fun nmsParticleSuite() {
        assertTabooTestPasses("TestNMSParticle", TestNMSParticle.check())
    }

    @LiveCase("bukkit-nms-stable passes TestNMSSign bytecode blockPosition remap check")
    fun nmsSignRemapSuite() {
        assertTabooTestPasses("TestNMSSign", TestNMSSign.check())
    }

    @LiveCase("bukkit-nms-ai passes full TestSimpleAi suite (goal/target selectors, replace, remove, lookAt, jump, navigation, lifecycle)")
    fun nmsSimpleAiSuite() {
        assertTabooTestPasses("TestSimpleAi", TestSimpleAi.check())
    }

    @LiveCase("bukkit-nms-legacy buildMap generates valid NMSMap and MapMeta ItemStack on obfuscated servers")
    @Suppress("DEPRECATION")
    fun nmsLegacyMapBuilder() {
        if (MinecraftVersion.isUnobfuscated) {
            return
        }
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB).apply {
            val g = createGraphics()
            g.color = Color.BLUE
            g.fillRect(0, 0, 16, 16)
            g.dispose()
        }
        val map = buildMap(img)
        val item = map.mapItem
        assertNotNull(item, "NMSMap.mapItem returned null")
        assertTrue(item.itemMeta is MapMeta, "Expected MapMeta on built map item, got ${item.itemMeta?.javaClass?.name}")
        assertTrue(map.mapView.renderers.isNotEmpty(), "NMSMap should attach a MapRenderer")
    }

    @LiveCase("6.5 multi-plugin & light-plugin isolation: same-named SharedNmsProxy runs on distinct AsmClassLoader.Scoped and survives light-plugin hot reload")
    fun multiPluginAndLightPluginNmsProxyIsolation() {
        // 1. 两个独立 Bukkit 插件（ProbeBukkit / ProbePeer）定义同名 com.probe.shared.SharedNmsProxy，轻插件 probe-light-eco 定义独立 LightEcoNmsProxy
        val bukkitVal = SharedNmsProxy.call()
        val peerPlugin = assertNotNull(org.bukkit.Bukkit.getPluginManager().getPlugin("ProbePeer"), "ProbePeer plugin not loaded")
        val peerCls = peerPlugin.javaClass.classLoader.loadClass("com.probe.peer.PeerApi")
        val peerVal = peerCls.getMethod("sharedNmsProxyTag").invoke(null) as String

        val container = assertNotNull(LightPluginRuntime.container(), "LightPluginContainer must be active")
        val ecoBefore = assertNotNull(container.get("probe-light-eco"), "probe-light-eco must be loaded")
        val ecoClsBefore = ecoBefore.classLoader.loadClass("com.probe.light.eco.LightEcoApi")
        val ecoValBefore = ecoClsBefore.getMethod("sharedNmsProxyTag").invoke(null) as String

        assertTrue(bukkitVal.startsWith("bukkit-nms:CraftServer:")) { "Unexpected ProbeBukkit nmsProxy output: $bukkitVal" }
        assertTrue(peerVal.startsWith("peer-nms:CraftServer:")) { "Unexpected ProbePeer nmsProxy output: $peerVal" }
        assertTrue(ecoValBefore.startsWith("light-eco-nms:CraftServer:")) { "Unexpected LightEco nmsProxy output: $ecoValBefore" }
        assertTrue(bukkitVal.contains("AsmClassLoader\$Scoped")) { "ProbeBukkit nmsProxy must load in AsmClassLoader.Scoped: $bukkitVal" }
        assertTrue(peerVal.contains("AsmClassLoader\$Scoped")) { "ProbePeer nmsProxy must load in AsmClassLoader.Scoped: $peerVal" }
        assertTrue(ecoValBefore.contains("AsmClassLoader\$Scoped")) { "LightEco nmsProxy must load in AsmClassLoader.Scoped: $ecoValBefore" }

        val loaderIdBukkit = bukkitVal.substringAfterLast('@')
        val loaderIdPeer = peerVal.substringAfterLast('@')
        val loaderIdEco1 = ecoValBefore.substringAfterLast('@')
        assertNotEquals(loaderIdBukkit, loaderIdPeer, "ProbeBukkit and ProbePeer must use distinct AsmClassLoader.Scoped instances")
        assertNotEquals(loaderIdBukkit, loaderIdEco1, "ProbeBukkit and probe-light-eco must use distinct AsmClassLoader.Scoped instances")
        assertNotEquals(loaderIdPeer, loaderIdEco1, "ProbePeer and probe-light-eco must use distinct AsmClassLoader.Scoped instances")

        // 2. 热重载轻插件 probe-light-eco，验证其 nmsProxy 分配全新的 AsmClassLoader.Scoped，无 LinkageError 且不命中旧缓存
        val reloadRes = container.reload("probe-light-eco")
        assertTrue(reloadRes.success) { "Reloading probe-light-eco failed: ${reloadRes.message}" }
        val ecoAfter = assertNotNull(container.get("probe-light-eco"))
        val ecoClsAfter = ecoAfter.classLoader.loadClass("com.probe.light.eco.LightEcoApi")
        val ecoValAfter = ecoClsAfter.getMethod("sharedNmsProxyTag").invoke(null) as String
        val loaderIdEco2 = ecoValAfter.substringAfterLast('@')
        assertTrue(ecoValAfter.startsWith("light-eco-nms:CraftServer:")) { "Unexpected LightEco post-reload nmsProxy output: $ecoValAfter" }
        assertNotEquals(loaderIdEco1, loaderIdEco2, "Reloaded light plugin must obtain a fresh AsmClassLoader.Scoped")
    }

    @LiveCase("6.5 shared kernel invariants: single Reflex.remapper registration and ProtocolHandler anchored on root host")
    fun sharedKernelNmsInvariants() {
        val remapperCount = Reflex.remapper.count { it is RemapReflex }
        if (MinecraftVersion.isUnobfuscated) {
            assertEquals(0, remapperCount, "Unobfuscated 26.1+ server must not register RemapReflex")
        } else {
            assertEquals(1, remapperCount, "Shared kernel must register exactly 1 RemapReflex across all plugins")
        }
        assertTrue(ProtocolHandler.isInjected(), "ProtocolHandler must be injected on live server")
        val hostId = assertNotNull(ProtocolHandler.hostPluginId, "ProtocolHandler.hostPluginId must be non-null")
        assertTrue(hostId == "ProbeBukkit" || hostId == "ProbePeer") {
            "ProtocolHandler must anchor on a root Bukkit host plugin, not light plugin (got $hostId)"
        }
    }
}

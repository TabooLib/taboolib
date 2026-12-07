package com.probe.bukkit.common

import org.bukkit.Bukkit
import org.bukkit.event.server.RemoteServerCommandEvent
import taboolib.common.TabooLib
import taboolib.common.light.LightPluginRuntime
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertFalse
import taboolib.verification.probe.LiveAssert.assertNotEquals
import taboolib.verification.probe.LiveAssert.assertNotNull
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite

@LiveTestSuite("common.isolation.multiplugin", order = 70)
object MultiPluginAndLightLiveSuite : LiveSuite {

    @LiveCase("shares identical CorePool ClassLoader and TabooLib class identity with ProbePeer")
    fun sharedCorePoolIdentity() {
        val peerCls = Class.forName("com.probe.peer.PeerApi", true, javaClass.classLoader)
        assertTrue(peerCls.getMethod("getEnabled").invoke(null) as Boolean, "ProbePeer must be enabled")
        val selfClHash = System.identityHashCode(TabooLib::class.java.classLoader)
        val selfClsHash = System.identityHashCode(TabooLib::class.java)
        val peerClHash = peerCls.getMethod("getCoreClassLoaderHash").invoke(null) as Int
        val peerClsHash = peerCls.getMethod("getTabooLibClassHash").invoke(null) as Int
        assertEquals(selfClHash, peerClHash, "CorePool ClassLoader must be shared between plugins")
        assertEquals(selfClsHash, peerClsHash, "TabooLib class identity must be shared between plugins")
    }

    @LiveCase("isolates same-named business class com.probe.shared.Box across plugins")
    fun sameNamedBusinessClassIsolation() {
        val peerCls = Class.forName("com.probe.peer.PeerApi", true, javaClass.classLoader)
        val peerBox = peerCls.getMethod("boxTag").invoke(null) as String
        assertEquals("bukkit-box", com.probe.shared.Box.tag())
        assertEquals("peer-box", peerBox)
    }

    @LiveCase("loads cross-plugin class without plugin.yml depend via IllegalAccess and preserves peer PlatformService")
    fun crossPluginIllegalAccessAndService() {
        val peerCls = Class.forName("com.probe.peer.PeerApi", true, javaClass.classLoader)
        assertEquals("ProbePeer", peerCls.getMethod("who").invoke(null))
        assertEquals("ProbePeer", peerCls.getMethod("getRegisteredServiceOwner").invoke(null))
    }

    @LiveCase("loads light-plugins (eco -> shop) in topological order with isolated contexts, listeners, commands, and data folders")
    fun lightPluginsTopologyAndRuntimeFeatures() {
        val container = assertNotNull(LightPluginRuntime.container(), "Native LightPluginContainer must be active")
        val eco = assertNotNull(container.get("probe-light-eco"), "probe-light-eco must be loaded")
        val shop = assertNotNull(container.get("probe-light-shop"), "probe-light-shop must be loaded")

        val ecoCls = eco.classLoader.loadClass("com.probe.light.eco.LightEcoApi")
        val shopCls = shop.classLoader.loadClass("com.probe.light.shop.LightShopApi")

        assertEquals("probe-light-eco", ecoCls.getMethod("getActivePluginId").invoke(null))
        assertEquals("probe-light-shop", shopCls.getMethod("getActivePluginId").invoke(null))
        assertEquals(1005, shopCls.getMethod("getQueriedEcoBalance").invoke(null))
        assertTrue(shopCls.getMethod("getEcoLoadedBeforeShop").invoke(null) as Boolean, "eco must load before shop")

        val ecoFolder = ecoCls.getMethod("getDataFolderPath").invoke(null) as String
        val shopFolder = shopCls.getMethod("getDataFolderPath").invoke(null) as String
        assertTrue(ecoFolder.endsWith("probe-light-eco")) { "Unexpected eco dataFolder: $ecoFolder" }
        assertTrue(shopFolder.endsWith("probe-light-shop")) { "Unexpected shop dataFolder: $shopFolder" }

        // 验证轻插件注册的真实 Bukkit 事件监听与 simpleCommand
        val ev = RemoteServerCommandEvent(Bukkit.getConsoleSender(), "eco-ping:initial")
        Bukkit.getPluginManager().callEvent(ev)
        assertEquals("eco-ping:initial|eco", ev.command, "Light plugin @SubscribeEvent must fire exactly once")

        val beforeCmd = ecoCls.getMethod("getCommandHitCount").invoke(null) as Int
        assertTrue(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "lighteco"), "Light plugin command 'lighteco' must dispatch")
        assertEquals(beforeCmd + 1, ecoCls.getMethod("getCommandHitCount").invoke(null) as Int)
    }

    @LiveCase("blocks unloading light-plugin with active hard dependents and cascade-reloads cleanly without leaking listeners")
    fun lightPluginUnloadGuardAndCascadingReload() {
        val container = assertNotNull(LightPluginRuntime.container(), "Native LightPluginContainer must be active")
        val oldEco = assertNotNull(container.get("probe-light-eco"))
        val oldShop = assertNotNull(container.get("probe-light-shop"))
        val oldEcoClHash = System.identityHashCode(oldEco.classLoader)
        val oldShopClHash = System.identityHashCode(oldShop.classLoader)
        val oldEcoCls = oldEco.classLoader.loadClass("com.probe.light.eco.LightEcoApi")
        val oldShopCls = oldShop.classLoader.loadClass("com.probe.light.shop.LightShopApi")

        // 1. 存在活跃硬依赖 probe-light-shop 时，直接卸载 probe-light-eco 必须被拒绝
        val blocked = container.unload("probe-light-eco")
        assertFalse(blocked.success, "Unloading probe-light-eco while probe-light-shop depends on it must fail")

        // 2. 级联热重载 probe-light-eco：必须逆序卸载 shop -> eco，再正序以全新 ClassLoader 重建
        val reloadRes = container.reload("probe-light-eco")
        assertTrue(reloadRes.success) { "Cascading reload of probe-light-eco failed: ${reloadRes.message}" }
        assertTrue(oldEcoCls.getMethod("getDisabled").invoke(null) as Boolean, "Old eco instance must have received DISABLE")
        assertTrue(oldShopCls.getMethod("getDisabled").invoke(null) as Boolean, "Old shop instance must have received DISABLE")

        val newEco = assertNotNull(container.get("probe-light-eco"))
        val newShop = assertNotNull(container.get("probe-light-shop"))
        assertNotEquals(oldEcoClHash, System.identityHashCode(newEco.classLoader), "Reload must construct fresh ClassLoader for eco")
        assertNotEquals(oldShopClHash, System.identityHashCode(newShop.classLoader), "Cascading reload must construct fresh ClassLoader for shop")

        // 3. 验证旧 Bukkit 监听器已彻底摘除：触发一次事件后必须仅有 1 个 '|eco'，绝不能变成 '|eco|eco'
        val afterReloadEvent = RemoteServerCommandEvent(Bukkit.getConsoleSender(), "eco-ping:reloaded")
        Bukkit.getPluginManager().callEvent(afterReloadEvent)
        assertEquals(
            "eco-ping:reloaded|eco",
            afterReloadEvent.command,
            "Reloaded light plugin listener must fire ONCE (duplicate '|eco|eco' means old listener leaked!)",
        )

        // 4. 验证重载后的命令路由到了新实例
        val newEcoCls = newEco.classLoader.loadClass("com.probe.light.eco.LightEcoApi")
        assertTrue(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "lighteco"))
        assertEquals(1, newEcoCls.getMethod("getCommandHitCount").invoke(null) as Int)

        // 5. 按逆序彻底卸载 shop -> eco，验证监听器归零后用 loadAll() 完整恢复
        assertTrue(container.unload("probe-light-shop").success)
        assertTrue(container.unload("probe-light-eco").success)
        val afterUnloadEvent = RemoteServerCommandEvent(Bukkit.getConsoleSender(), "eco-ping:unloaded")
        Bukkit.getPluginManager().callEvent(afterUnloadEvent)
        assertEquals(
            "eco-ping:unloaded",
            afterUnloadEvent.command,
            "Unloaded light plugin must not receive any Bukkit events",
        )

        val restored = container.loadAll()
        assertTrue(restored.all { it.success }) { "loadAll() recovery failed: $restored" }
        assertNotNull(container.get("probe-light-eco"))
        assertNotNull(container.get("probe-light-shop"))
    }
}

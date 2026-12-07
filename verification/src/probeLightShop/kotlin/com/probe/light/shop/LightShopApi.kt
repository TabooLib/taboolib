package com.probe.light.shop

import com.probe.light.eco.LightEcoApi
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.platform.function.getDataFolder

/** 真实轻插件 2（depend: probe-light-eco，验证轻插件拓扑加载、独立数据目录、级联热重载与跨轻插件类可见性）。 */
object LightShopApi {

    @JvmStatic
    @Volatile
    var loadOrderSeq: Long = 0

    @JvmStatic
    @Volatile
    var activePluginId: String = ""

    @JvmStatic
    @Volatile
    var dataFolderPath: String = ""

    @JvmStatic
    @Volatile
    var queriedEcoBalance: Int = -1

    @JvmStatic
    @Volatile
    var ecoLoadedBeforeShop: Boolean = false

    @JvmStatic
    @Volatile
    var disabled: Boolean = false

    @Awake(LifeCycle.ENABLE)
    fun onEnable() {
        loadOrderSeq = System.nanoTime()
        activePluginId = TabooLib.activeContext().pluginId
        dataFolderPath = getDataFolder().absolutePath
        queriedEcoBalance = LightEcoApi.balanceOf("steve")
        ecoLoadedBeforeShop = LightEcoApi.loadOrderSeq > 0 && LightEcoApi.loadOrderSeq <= loadOrderSeq
        disabled = false
    }

    @Awake(LifeCycle.DISABLE)
    fun onDisable() {
        disabled = true
    }
}

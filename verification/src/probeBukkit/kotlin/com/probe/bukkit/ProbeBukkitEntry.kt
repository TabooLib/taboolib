package com.probe.bukkit

import taboolib.common.LifeCycle
import taboolib.common.platform.Awake
import taboolib.common.platform.Plugin
import taboolib.common.platform.function.submit
import taboolib.verification.probe.ProbeEngine

@Awake
object ProbeBukkitEntry : Plugin() {

    val lifecycleEvents = ArrayList<LifeCycle>()

    override fun onLoad() {
        lifecycleEvents += LifeCycle.LOAD
    }

    override fun onEnable() {
        lifecycleEvents += LifeCycle.ENABLE
    }

    override fun onActive() {
        lifecycleEvents += LifeCycle.ACTIVE
        // 仅在首次启动（报告尚未写出）时自动执行全套真服探针，避免 /taboo dev reload 时重复覆写冷启报告
        val reportPath = System.getProperty("taboolib.probe.report", "").trim()
        if (reportPath.isNotEmpty() && java.io.File(reportPath).isFile) {
            return
        }
        // 等待同服轻插件与全部 @Schedule 稳定就绪后执行全套真服探针
        submit(delay = 20L) {
            ProbeEngine.runAndWriteReport()
        }
    }

    override fun onDisable() {
        lifecycleEvents += LifeCycle.DISABLE
    }
}

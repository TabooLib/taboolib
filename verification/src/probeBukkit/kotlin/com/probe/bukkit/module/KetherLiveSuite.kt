package com.probe.bukkit.module

import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.light.LightPluginRuntime
import taboolib.common.platform.Awake
import taboolib.common.platform.function.submit
import taboolib.module.kether.Kether
import taboolib.module.kether.KetherParser
import taboolib.module.kether.KetherShell
import taboolib.module.kether.ScriptOptions
import taboolib.module.kether.actionNow
import taboolib.module.kether.scriptParser
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertFalse
import taboolib.verification.probe.LiveAssert.assertNotNull
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object ProbeKetherActions {

    @KetherParser(["probe_mul"], namespace = "probe_ns")
    fun probeMul() = scriptParser {
        val a = it.nextInt()
        val b = it.nextInt()
        actionNow {
            "${TabooLib.activeContext().pluginId}:${a * b}"
        }
    }
}

@LiveTestSuite("module.minecraft.kether", order = 120)
object KetherLiveSuite : LiveSuite {

    private const val CROSS_ASYNC_SCRIPT = "set mid to peer_combine eco_async\nwait 0.1s\njoin [ &mid probe_mul 3 4 ] by \"|\""

    private val crossAsyncDone = AtomicBoolean(false)
    private val crossAsyncResult = AtomicReference<String>("")
    private val crossAsyncError = AtomicReference<Throwable?>(null)

    @Awake(LifeCycle.ACTIVE)
    fun triggerCrossPluginAsyncScript() {
        // 延迟 2 tick 待同服轻插件 probe-light-eco 完成挂载，异步跑三插件交叉 Kether 脚本，
        // 验证：probe-light-eco 异步线程 -> ProbePeer 组合动作上下文不串台 -> 嵌套回 ProbeBukkit -> wait 1 续执行仍持 ProbeBukkit 上下文
        submit(delay = 2L) {
            try {
                val opts = ScriptOptions.builder()
                    .namespace(listOf("probe_ns", "peer_ns", "eco_ns"))
                    .useCache(true)
                    .sandbox(false)
                    .build()
                KetherShell.eval(CROSS_ASYNC_SCRIPT, opts).whenComplete { value, ex ->
                    if (ex != null) {
                        crossAsyncError.set(ex)
                    } else {
                        crossAsyncResult.set(value?.toString() ?: "")
                    }
                    crossAsyncDone.set(true)
                }
            } catch (t: Throwable) {
                crossAsyncError.set(t)
                crossAsyncDone.set(true)
            }
        }
    }

    @LiveCase("auto-discovers @KetherParser via compile-time index and isolates action by namespace")
    fun customKetherParserAndNamespaceIsolation() {
        val okOpts = ScriptOptions.builder()
            .namespace(listOf("probe_ns"))
            .sandbox(false)
            .build()
        val result = KetherShell.eval("probe_mul 6 7", okOpts).get(5, TimeUnit.SECONDS)
        assertEquals("ProbeBukkit:42", result.toString())

        // 未声明 probe_ns 时，不能解析到 probe_mul（关闭 tolerance parser 验证严格失败 + registry 查询为空）
        assertFalse(
            Kether.scriptRegistry.getParser("probe_mul", listOf("other_ns")).isPresent,
            "Kether registry must not resolve 'probe_mul' under namespace 'other_ns'",
        )
        val prevTolerance = Kether.isAllowToleranceParser
        Kether.isAllowToleranceParser = false
        try {
            val wrongNsOpts = ScriptOptions.builder()
                .namespace(listOf("other_ns"))
                .sandbox(false)
                .build()
            val failedWithoutNs = runCatching {
                KetherShell.eval("probe_mul 6 7", wrongNsOpts).get(5, TimeUnit.SECONDS)
            }.isFailure
            assertTrue(failedWithoutNs, "probe_mul must fail to parse outside namespace 'probe_ns' when tolerance parser is off")
        } finally {
            Kether.isAllowToleranceParser = prevTolerance
        }
    }

    @LiveCase("switches active PluginContext to owner when invoking another light-plugin's Kether action and evicts on unload")
    fun crossPluginKetherContextAndUnloadEviction() {
        val container = assertNotNull(LightPluginRuntime.container(), "LightPluginContainer must be active")
        assertNotNull(container.get("probe-light-eco"), "probe-light-eco must be loaded")

        // 1. 在 ProbeBukkit 上下文调用轻插件 probe-light-eco 注册的动作并开启缓存，动作内部 activeContext 必须自动切为 probe-light-eco
        val ecoOpts = ScriptOptions.builder()
            .namespace(listOf("eco_ns"))
            .useCache(true)
            .sandbox(false)
            .build()
        val ownerResult = KetherShell.eval("eco_owner", ecoOpts).get(5, TimeUnit.SECONDS)
        assertEquals("eco:probe-light-eco", ownerResult.toString())

        // 2. 卸载轻插件后，eco_owner 必须从共享 Kether.scriptRegistry 自动摘除，且驱逐 ProbeBukkit 依赖它的跨插件脚本缓存，同时不能误删 ProbeBukkit 的 probe_mul
        val cacheMap = KetherShell.mainCache.scriptMap
        assertTrue(
            cacheMap.keys.any { it.contains("eco_owner") },
            "Cross-plugin Kether script 'eco_owner' must be present in ProbeBukkit mainCache before unloading probe-light-eco",
        )
        assertTrue(container.unload("probe-light-shop").success)
        assertTrue(container.unload("probe-light-eco").success)
        try {
            assertFalse(
                Kether.scriptRegistry.getParser("eco_owner", "eco_ns").isPresent,
                "Unloading probe-light-eco must evict its Kether action from shared registry",
            )
            assertFalse(
                cacheMap.keys.any { it.contains("eco_owner") },
                "Unloading probe-light-eco must evict ProbeBukkit's cached cross-plugin script",
            )
            assertTrue(
                Kether.scriptRegistry.getParser("probe_mul", "probe_ns").isPresent,
                "Unloading probe-light-eco must not disturb ProbeBukkit's Kether actions",
            )
        } finally {
            val restored = container.loadAll()
            assertTrue(restored.all { it.success }) { "Failed to restore light plugins after Kether unload check: $restored" }
        }
    }

    @LiveCase("three plugins (ProbeBukkit -> ProbePeer -> light probe-light-eco -> ProbeBukkit) cross-invoke async Kether actions with exact PluginContext isolation")
    fun threePluginCrossAsyncInteractionAndCacheEviction() {
        assertTrue(crossAsyncDone.get(), "Cross-plugin async Kether script did not complete within 18 server ticks")
        val err = crossAsyncError.get()
        assertTrue(err == null) { "Cross-plugin async Kether script failed: ${err?.stackTraceToString()}" }
        assertEquals(
            "peer[ProbePeer|arg=eco-async:probe-light-eco|back=ProbeBukkit:10]|ProbeBukkit:12",
            crossAsyncResult.get(),
        )
    }
}

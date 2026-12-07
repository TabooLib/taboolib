package com.probe.bukkit.common

import org.bukkit.Bukkit
import taboolib.boot.Environment
import taboolib.boot.MavenRepository.Artifact
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.env.RuntimeEnvAssets
import taboolib.common.function.debounce
import taboolib.common.platform.Awake
import taboolib.common.platform.Schedule
import taboolib.common.platform.function.submit
import taboolib.common.util.runSync
import taboolib.common.util.sync
import taboolib.expansion.DispatcherType
import taboolib.expansion.submitChain
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertFalse
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

object ProbeScheduleCounter {
    val ticks = AtomicInteger(0)
    val lastContextId = AtomicReference<String>("")

    val asyncDone = AtomicBoolean(false)
    val asyncWasPrimary = AtomicBoolean(true)
    val asyncContextId = AtomicReference<String>("")

    val chainDone = AtomicBoolean(false)
    val chainAsyncWasPrimary = AtomicBoolean(true)
    val chainSyncWasPrimary = AtomicBoolean(false)
    val chainResult = AtomicReference<String>("")
    val chainErrorCaptured = AtomicReference<String>("")
    val repeatErrorTicks = AtomicInteger(0)
    val repeatErrorCaptured = AtomicReference<String>("")

    val syncHopDone = AtomicBoolean(false)
    val syncHopResult = AtomicReference<String>("")
    val syncHopErrorMessage = AtomicReference<String>("")

    val debounceHits = CopyOnWriteArrayList<String>()
    val debounceCancelledHits = AtomicInteger(0)

    @Schedule(period = 5L)
    fun tick() {
        ticks.incrementAndGet()
        lastContextId.set(TabooLib.activeContext().pluginId)
    }

    @Awake(LifeCycle.ACTIVE)
    fun triggerAsyncProbes() {
        submit(async = true) {
            asyncWasPrimary.set(Bukkit.isPrimaryThread())
            asyncContextId.set(TabooLib.activeContext().pluginId)
            asyncDone.set(true)

            val hopped = sync {
                "primary=${Bukkit.isPrimaryThread()}:${TabooLib.activeContext().pluginId}"
            }
            syncHopResult.set(hopped)
            try {
                sync<String> { throw IllegalArgumentException("live-sync-boom") }
            } catch (ex: IllegalArgumentException) {
                syncHopErrorMessage.set(ex.message ?: "")
            }
            syncHopDone.set(true)
        }

        val burstDebounce = debounce<String, String>(delay = 150L, async = true) { k, v ->
            debounceHits += "$k:$v"
        }
        burstDebounce("k1", "first")
        burstDebounce("k1", "second")
        burstDebounce("k1", "final")

        val cancelledDebounce = debounce(delay = 150L, async = true) {
            debounceCancelledHits.incrementAndGet()
        }
        cancelledDebounce()
        cancelledDebounce.clearAll()

        submitChain {
            val fromAsync = async {
                chainAsyncWasPrimary.set(Bukkit.isPrimaryThread())
                "async:${TabooLib.activeContext().pluginId}"
            }
            val fromSync = sync {
                chainSyncWasPrimary.set(Bukkit.isPrimaryThread())
                "$fromAsync->sync:${TabooLib.activeContext().pluginId}"
            }
            chainResult.set(fromSync)
            chainDone.set(true)
        }

        // 真服验证 submitChain 异常透传与 RepeatChain 抛错自动 cancel（不无限刷报错）
        submitChain<String>(DispatcherType.ASYNC) {
            sync<String> { throw IllegalStateException("live-chain-boom") }
        }.whenComplete { _, ex ->
            val cause = if (ex is java.util.concurrent.CompletionException && ex.cause != null) ex.cause else ex
            chainErrorCaptured.set(cause?.message ?: "")
        }

        submitChain<String>(DispatcherType.SYNC) {
            sync(period = 1L, now = false, delay = 0L) {
                if (repeatErrorTicks.incrementAndGet() == 2) {
                    throw IllegalArgumentException("live-repeat-boom")
                }
                "ok"
            }
        }.whenComplete { _, ex ->
            val cause = if (ex is java.util.concurrent.CompletionException && ex.cause != null) ex.cause else ex
            repeatErrorCaptured.set(cause?.message ?: "")
        }
    }
}

/**
 * 合并覆盖真服调度（@Schedule / submit / sync / Debounce / basic-submit-chain 异常与自动取消）
 * 与 RuntimeEnvAssets（冷启动 SHA-1 下载 / 断网温启动缓存命中）。
 */
@LiveTestSuite("common.platform.schedule_env", order = 40)
object ScheduleAndEnvLiveSuite : LiveSuite {

    private const val PLAIN_TEXT = "taboolib-live-runtime-asset-v1"
    private const val PACKED_TEXT = "taboolib-live-zipped-asset-v1"

    @LiveCase("@Schedule, submit(async=true), and sync()/runSync preserve PluginContext and propagate exceptions without deadlock")
    fun scheduleAsyncAndSyncHop() {
        assertTrue(ProbeScheduleCounter.ticks.get() >= 1) {
            "Expected @Schedule to tick at least once before ACTIVE+20t, got ${ProbeScheduleCounter.ticks.get()}"
        }
        assertEquals("ProbeBukkit", ProbeScheduleCounter.lastContextId.get())
        assertTrue(ProbeScheduleCounter.asyncDone.get(), "Async submit did not complete before ACTIVE+20t")
        assertFalse(ProbeScheduleCounter.asyncWasPrimary.get(), "Async submit must not execute on primary thread")
        assertEquals("ProbeBukkit", ProbeScheduleCounter.asyncContextId.get())
        assertTrue(ProbeScheduleCounter.syncHopDone.get(), "Async sync() probe did not complete before ACTIVE+20t")
        assertEquals("primary=true:ProbeBukkit", ProbeScheduleCounter.syncHopResult.get())
        assertEquals("live-sync-boom", ProbeScheduleCounter.syncHopErrorMessage.get())
        assertEquals("inline-ok", runSync { "inline-ok" })
    }

    @LiveCase("Debounce collapses burst calls to final payload and Singleton.clearAll() cancels pending task on real server")
    fun debounceCollapseAndCancelOnRealServer() {
        assertEquals(listOf("k1:final"), ProbeScheduleCounter.debounceHits)
        assertEquals(0, ProbeScheduleCounter.debounceCancelledHits.get())
    }

    @LiveCase("basic-submit-chain switches threads cleanly, completes exceptionally on error, and auto-cancels failing repeat chains")
    fun submitChainSwitchErrorAndRepeatAutoCancel() {
        assertTrue(ProbeScheduleCounter.chainDone.get(), "submitChain did not complete before ACTIVE+20t")
        assertFalse(ProbeScheduleCounter.chainAsyncWasPrimary.get(), "submitChain async{} must run off primary thread")
        assertTrue(ProbeScheduleCounter.chainSyncWasPrimary.get(), "submitChain sync{} must hop back to primary thread")
        assertEquals("async:ProbeBukkit->sync:ProbeBukkit", ProbeScheduleCounter.chainResult.get())
        assertEquals("live-chain-boom", ProbeScheduleCounter.chainErrorCaptured.get())
        assertEquals("live-repeat-boom", ProbeScheduleCounter.repeatErrorCaptured.get())
        assertEquals(2, ProbeScheduleCounter.repeatErrorTicks.get(), "Failing repeat chain must stop immediately after throwing")
    }

    @LiveCase("RuntimeEnvAssets downloads plain & zipped assets on cold start and hits offline SHA-1 cache on warm start")
    fun runtimeAssetsColdDownloadAndWarmCacheHit() {
        val repoUrl = System.getProperty("taboolib.probe.repo").orEmpty()
        assertTrue(repoUrl.isNotEmpty(), "Expected -Dtaboolib.probe.repo system property")

        val plainSha1 = Artifact.sha1(PLAIN_TEXT.toByteArray(StandardCharsets.UTF_8))
        val packedSha1 = Artifact.sha1(PACKED_TEXT.toByteArray(StandardCharsets.UTF_8))
        val assets = RuntimeEnvAssets()

        assets.loadAssets("probe/live-plain.txt", plainSha1, "$repoUrl/assets/probe-asset.txt", zip = false)
        assets.loadAssets("probe/live-packed.dat", packedSha1, "$repoUrl/assets/probe-packed.dat", zip = true)

        val root = File(Environment.fileAssets())
        val plainFile = File(root, "probe/live-plain.txt")
        val packedFile = File(root, "probe/live-packed.dat")
        assertTrue(plainFile.isFile, "Expected downloaded asset ${plainFile.absolutePath}")
        assertTrue(packedFile.isFile, "Expected extracted zip asset ${packedFile.absolutePath}")
        assertEquals(PLAIN_TEXT, plainFile.readText(StandardCharsets.UTF_8))
        assertEquals(PACKED_TEXT, packedFile.readText(StandardCharsets.UTF_8))
    }
}

package com.probe.peer

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.HandlerList
import org.tabooproject.reflex.Reflex.Companion.invokeConstructor
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.platform.PlatformFactory
import taboolib.common.platform.PlatformService
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.command.simpleCommand
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.getDataFolder
import taboolib.common.platform.function.submit
import taboolib.common.runtime.PluginContext
import taboolib.module.kether.KetherParser
import taboolib.module.kether.KetherShell
import taboolib.module.kether.ScriptOptions
import taboolib.module.kether.combinationParser
import taboolib.module.nms.MinecraftVersion
import taboolib.module.nms.PacketReceiveEvent
import taboolib.module.nms.PacketSendEvent
import taboolib.module.nms.ProtocolHandler
import taboolib.module.nms.inputSign
import taboolib.module.nms.nmsClass
import taboolib.module.nms.sendPacketBlocking
import taboolib.module.nms.sendScoreboard
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertNotNull
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.ProbeEngine
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 仅由 ProbePeer 声明的自定义 Bukkit 事件，用于验证另一插件通过 @SubscribeEvent(bind) + OptionalEvent 软绑定。 */
class PeerSoftBukkitEvent(var tag: String) : Event() {
    override fun getHandlers(): HandlerList = HANDLERS

    companion object {
        private val HANDLERS = HandlerList()
        @JvmStatic
        fun getHandlerList(): HandlerList = HANDLERS
    }
}

@PlatformService
interface SharedDemoService {
    fun owner(): String
}

@Awake
object PeerDemoServiceImpl : SharedDemoService {
    override fun owner(): String = "ProbePeer"
}

/**
 * 同服第二插件探针：验证同 CorePool 共享身份、同名类隔离、无 depend 双向 IllegalAccess、独立 PlatformService、
 * 数据目录隔离、多插件同名 nmsProxy / PacketSendEvent / NMSScoreboard 隔离，以及热重载宿主交接后在线玩家通道无缝重注。
 */
object PeerApi {

    @JvmStatic
    @Volatile
    var enabled: Boolean = false

    @JvmStatic
    @Volatile
    var coreClassLoaderHash: Int = 0

    @JvmStatic
    @Volatile
    var tabooLibClassHash: Int = 0

    @JvmStatic
    @Volatile
    var registeredServiceOwner: String = "NONE"

    @JvmStatic
    @Volatile
    var dataFolderName: String = ""

    @JvmStatic
    @Volatile
    var pluginContext: PluginContext? = null

    @JvmStatic
    val packetSendHits = AtomicInteger(0)

    @JvmStatic
    val packetHealthSendHits = AtomicInteger(0)

    @JvmStatic
    val packetReceiveHits = AtomicInteger(0)

    @JvmStatic
    val observedSendContexts = CopyOnWriteArraySet<String>()

    @JvmStatic
    val observedReceiveContexts = CopyOnWriteArraySet<String>()

    @JvmStatic
    fun boxTag(): String = com.probe.shared.Box.tag()

    @JvmStatic
    fun sharedNmsProxyTag(): String = com.probe.shared.SharedNmsProxy.call()

    @JvmStatic
    fun who(): String = "ProbePeer"

    @JvmStatic
    fun resetPacketCounters() {
        packetSendHits.set(0)
        packetHealthSendHits.set(0)
        packetReceiveHits.set(0)
        observedSendContexts.clear()
        observedReceiveContexts.clear()
    }

    @JvmStatic
    fun getPacketSendCount(): Int = packetSendHits.get()

    @JvmStatic
    fun getHealthPacketSendCount(): Int = packetHealthSendHits.get()

    @JvmStatic
    fun getPacketReceiveCount(): Int = packetReceiveHits.get()

    @JvmStatic
    fun getObservedSendContextsCsv(): String = observedSendContexts.sorted().joinToString(",")

    @JvmStatic
    fun getObservedReceiveContextsCsv(): String = observedReceiveContexts.sorted().joinToString(",")

    @JvmStatic
    fun sendPeerScoreboard(player: Player, title: String, line: String) {
        val ctx = TabooLib.contextOf(PeerApi::class.java)
        taboolib.common.runtime.ScopedContext.runWith(ctx) {
            player.sendScoreboard(title, line)
        }
    }

    @JvmStatic
    fun clearPeerScoreboard(player: Player) {
        val ctx = TabooLib.contextOf(PeerApi::class.java)
        taboolib.common.runtime.ScopedContext.runWith(ctx) {
            player.sendScoreboard()
        }
    }

    @JvmStatic
    fun fireSoftBukkitEvent(tag: String): String {
        val event = PeerSoftBukkitEvent(tag)
        Bukkit.getPluginManager().callEvent(event)
        return event.tag
    }

    @SubscribeEvent
    fun onPacketSend(e: PacketSendEvent) {
        packetSendHits.incrementAndGet()
        if (e.packet.name == "ClientboundSetHealthPacket" || e.packet.name == "PacketPlayOutUpdateHealth") {
            packetHealthSendHits.incrementAndGet()
        }
        observedSendContexts += TabooLib.activeContext().pluginId
    }

    @SubscribeEvent
    fun onPacketReceive(e: PacketReceiveEvent) {
        packetReceiveHits.incrementAndGet()
        observedReceiveContexts += TabooLib.activeContext().pluginId
    }

    @Awake(LifeCycle.ENABLE)
    fun onEnable() {
        enabled = true
        pluginContext = TabooLib.activeContext()
        coreClassLoaderHash = System.identityHashCode(TabooLib::class.java.classLoader)
        tabooLibClassHash = System.identityHashCode(TabooLib::class.java)
        registeredServiceOwner = PlatformFactory.getServiceOrNull<SharedDemoService>()?.owner() ?: "MISSING"
        dataFolderName = getDataFolder().name

        simpleCommand("probepeerhandoff", permissionDefault = PermissionDefault.OP) { _, _ ->
            runHandoffVerification()
        }
    }

    @Awake(LifeCycle.DISABLE)
    fun onDisable() {
        enabled = false
    }

    /**
     * 真服三插件 Kether 交叉互调探针（刻意使用 @Deprecated 6.x shared = true 参数验证真服编译期索引兼容）：
     * 1. 接收任意异步子参数（如轻插件 probe-light-eco 的 eco_async）；
     * 2. 子参数异步完成后，回调体仍精确持有 ProbePeer 上下文；
     * 3. 回调体内再嵌套 KetherShell.eval 反向调用 ProbeBukkit 的 probe_mul。
     */
    @Suppress("DEPRECATION")
    @KetherParser(["peer_combine"], namespace = "peer_ns", shared = true)
    fun peerCombineParser() = combinationParser {
        it.group(text()).apply(it) { inner ->
            now {
                val selfCtx = TabooLib.activeContext().pluginId
                val backToBukkit = KetherShell.eval(
                    "probe_mul 2 5",
                    ScriptOptions.builder().namespace(listOf("probe_ns")).sandbox(false).build(),
                ).get(5, TimeUnit.SECONDS)
                "peer[$selfCtx|arg=$inner|back=$backToBukkit]"
            }
        }
    }

    /**
     * 在 ProbeBukkit 热重载完成后（ProbeBot 仍保持在线），由存活宿主 ProbePeer 验证：
     * 1. ProtocolHandler 宿主已平滑交接给 ProbePeer；
     * 2. MeteorInjector 已为仍在线的 ProbeBot 重注 PacketInterceptor，发包事件同时被 ProbePeer、重载后的 ProbeBukkit、轻插件 probe-light-eco 捕获，且 ProbeBukkit 仅触发 1 次（旧监听器无泄漏）；
     * 3. ProbePeer 自身的 NMSScoreboard 记分板在首个调用插件 ProbeBukkit 卸载重载后依然完全正常；
     * 4. 实时牌子输入回调（入站 PacketReceiveEvent）在宿主交接后依然可在在线玩家通道上收到并正确路由至上下文。
     */
    private fun runHandoffVerification() {
        val outPath = System.getProperty("taboolib.probe.handoffReport")?.trim().orEmpty()
        if (outPath.isEmpty()) return
        val outFile = File(outPath)
        val records = ArrayList<ProbeEngine.CaseRecord>()

        fun runCase(name: String, block: () -> Unit) {
            val start = System.currentTimeMillis()
            records += try {
                block()
                ProbeEngine.CaseRecord("live.nms.handoff", name, "PASS", System.currentTimeMillis() - start)
            } catch (ex: Throwable) {
                ProbeEngine.CaseRecord(
                    suite = "live.nms.handoff",
                    name = name,
                    status = "FAIL",
                    durationMs = System.currentTimeMillis() - start,
                    message = ex.message ?: ex.javaClass.name,
                    stackTrace = ex.stackTraceToString(),
                )
            }
        }

        val player = Bukkit.getOnlinePlayers().firstOrNull { it.name == "ProbeBot" }
        val bukkitPlugin = Bukkit.getPluginManager().getPlugin("ProbeBukkit")
        val bukkitBotCls = bukkitPlugin?.javaClass?.classLoader?.let { cl ->
            runCatching { Class.forName("com.probe.bukkit.common.PlayerBotProbe", true, cl) }.getOrNull()
        }

        runCase("ProtocolHandler hands off host ownership to surviving ProbePeer after ProbeBukkit reload") {
            assertTrue(ProtocolHandler.isInjected(), "ProtocolHandler must remain injected after host reload")
            assertEquals("ProbePeer", ProtocolHandler.hostPluginId, "ProtocolHandler host must hand off to ProbePeer after ProbeBukkit reload")
            assertNotNull(player, "ProbeBot must stay connected across host reload")
        }

        runCase("MeteorInjector re-injects live online player channel across host handoff without leaking old listeners") {
            val p = assertNotNull(player, "ProbeBot offline")
            val bCls = assertNotNull(bukkitBotCls, "Reloaded ProbeBukkit PlayerBotProbe not found")
            resetPacketCounters()
            bCls.getMethod("resetHealthCounter").invoke(null)

            val container = taboolib.common.light.LightPluginRuntime.container()
            val ecoCls = container?.get("probe-light-eco")?.classLoader?.loadClass("com.probe.light.eco.LightEcoApi")
            ecoCls?.getMethod("resetPacketCounters")?.invoke(null)

            val packetName = when {
                MinecraftVersion.isUnobfuscated -> "network.protocol.game.ClientboundSetHealthPacket"
                MinecraftVersion.isUniversal -> "ClientboundSetHealthPacket"
                else -> "PacketPlayOutUpdateHealth"
            }
            val packet = nmsClass(packetName).invokeConstructor(p.health.toFloat(), p.foodLevel, p.saturation)
            p.sendPacketBlocking(packet)

            val deadline = System.currentTimeMillis() + 2000L
            while (System.currentTimeMillis() < deadline) {
                val peerReady = getHealthPacketSendCount() >= 1
                val bukkitReady = (bCls.getMethod("getHealthSendCount").invoke(null) as Int) >= 1
                val ecoReady = ecoCls == null || (ecoCls.getMethod("getHealthPacketSendCount").invoke(null) as Int) >= 1
                if (peerReady && bukkitReady && ecoReady) break
                Thread.sleep(10L)
            }
            Thread.sleep(50L)

            // 1. 存活新宿主 ProbePeer 捕获出站包
            assertTrue(getHealthPacketSendCount() >= 1) {
                "ProbePeer must observe PacketSendEvent on live player after host handoff (count=${getHealthPacketSendCount()})"
            }
            assertTrue("ProbePeer" in observedSendContexts, "ProbePeer PacketSendEvent must run with ProbePeer context")

            // 2. 热重载后的新版 ProbeBukkit 恰好捕获 1 次（0 = 丢失拦截器，>=2 = 旧版本监听器泄漏！）
            val bukkitHits = bCls.getMethod("getHealthSendCount").invoke(null) as Int
            assertEquals(1, bukkitHits, "Reloaded ProbeBukkit must observe PacketSendEvent exactly ONCE (0=dropped interceptor, >=2=old listener leaked)")

            // 3. 轻插件 probe-light-eco 在宿主热重载后仍能持续拦截出站包
            if (ecoCls != null) {
                val ecoHits = ecoCls.getMethod("getHealthPacketSendCount").invoke(null) as Int
                assertTrue(ecoHits >= 1) {
                    "Light plugin probe-light-eco must continue observing PacketSendEvent after host reload (count=$ecoHits)"
                }
            }
        }

        runCase("NMSScoreboard remains functional for ProbePeer after first-calling plugin ProbeBukkit unloads and reloads") {
            val p = assertNotNull(player, "ProbeBot offline")
            sendPeerScoreboard(p, "PEER_POST_RELOAD", "line-ok")
            clearPeerScoreboard(p)
        }

        // 同时让重载后的 ProbeBukkit 在线重绑 onQuit + Debounce/Throttle，便于 Bot 随后断连验收退出清理
        if (player != null && bukkitBotCls != null) {
            runCatching { bukkitBotCls.getMethod("rearmQuitProbeAfterReload", Player::class.java).invoke(null, player) }
        }

        // 4. 验证宿主交接后在线玩家通道的入站 PacketReceiveEvent（通过真实牌子编辑器往返）
        val signHit = AtomicReference<String>("")
        if (player != null) {
            player.inputSign(arrayOf("E2E")) { lines ->
                signHit.set("${TabooLib.activeContext().pluginId}:${lines.firstOrNull().orEmpty()}")
            }
        }
        // 按真实墙钟时间轮询等待 Mineflayer 延迟 100ms 提交 update_sign 并在主线程触发回调
        val signDeadline = System.currentTimeMillis() + 3_000L
        fun finishHandoff() {
            if (player != null && signHit.get().isEmpty() && System.currentTimeMillis() < signDeadline) {
                submit(delay = 2L) { finishHandoff() }
                return
            }
            runCase("Inbound PacketReceiveEvent & NMSSign callback survive host handoff on live player channel") {
                assertNotNull(player, "ProbeBot offline")
                assertEquals(
                    "ProbePeer:E2E",
                    signHit.get(),
                    "Sign update packet from live Mineflayer client must pass through re-injected channel and run in ProbePeer context",
                )
            }
            ProbeEngine.writeReport(
                outFile = outFile,
                env = System.getProperty("taboolib.probe.env", "unknown"),
                phase = "host-handoff",
                records = records,
            )
            val passed = records.count { it.status == "PASS" }
            val failed = records.count { it.status == "FAIL" }
            Bukkit.getLogger().info("[PROBE_HANDOFF_DONE] total=${records.size} passed=$passed failed=$failed")
        }
        submit(delay = 4L) { finishHandoff() }
    }
}

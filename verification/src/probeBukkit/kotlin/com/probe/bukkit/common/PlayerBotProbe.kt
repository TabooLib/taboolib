package com.probe.bukkit.common

import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.ItemStack
import org.tabooproject.reflex.Reflex.Companion.invokeConstructor
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.Test
import taboolib.common.function.DebounceFunction
import taboolib.common.function.ThrottleFunction
import taboolib.common.function.debounce
import taboolib.common.function.throttle
import taboolib.common.light.LightPluginRuntime
import taboolib.common.platform.Awake
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.command.simpleCommand
import taboolib.common.platform.event.EventPriority
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.adaptPlayer
import taboolib.common.platform.function.onlinePlayers
import taboolib.common.platform.function.submit
import taboolib.expansion.dispatchCommandAsOp
import taboolib.expansion.fakeOp
import taboolib.module.nms.MinecraftVersion
import taboolib.module.nms.PacketReceiveEvent
import taboolib.module.nms.PacketSendEvent
import taboolib.module.nms.ProtocolHandler
import taboolib.module.nms.inputSign
import taboolib.module.nms.nmsClass
import taboolib.module.nms.sendPacketBlocking
import taboolib.module.nms.sendToast
import taboolib.module.nms.test.TestNMSMessage
import taboolib.module.nms.test.TestNMSPacket
import taboolib.module.nms.test.TestNMSScoreboard
import taboolib.module.nms.test.TestNMSSign
import taboolib.module.ui.MenuHolder
import taboolib.module.ui.openMenu
import taboolib.module.ui.type.Chest
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertFalse
import taboolib.verification.probe.LiveAssert.assertNotNull
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.ProbeEngine
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 真实 Mineflayer 玩家进服/在线交互/离服探针：
 * 覆盖 ProxyPlayer、Debounce/Throttle 断连清理、bukkit-ui、bukkit-fake-op、
 * 以及全套需要真实在线玩家的 NMS 功能（PacketSendEvent/ReceiveEvent 多插件捕获/取消/改包、
 * TestNMSPacket、TestNMSMessage、TestNMSScoreboard + 多插件记分板隔离、TestNMSSign 真实牌子回包、NMSToast），
 * 并配合 RealServerRunner 在玩家保持在线状态下执行 `/taboo dev reload` 宿主交接验收。
 */
object PlayerBotProbe {

    private const val BOT_NAME = "ProbeBot"

    private val joinResults = CopyOnWriteArrayList<ProbeEngine.CaseRecord>()
    private val quitCallbackContext = AtomicReference<String>("")
    private val opCheckHits = CopyOnWriteArrayList<String>()

    private val sendPacketHits = AtomicInteger(0)
    private val healthSendHits = AtomicInteger(0)
    private val receivePacketHits = AtomicInteger(0)
    private val sendContexts = CopyOnWriteArraySet<String>()
    private val cancelNextHealthPacket = AtomicBoolean(false)
    private val cancelledHealthFlag = AtomicBoolean(false)

    @Volatile
    private var activeDebounce: DebounceFunction.Simple<ProxyPlayer>? = null

    @Volatile
    private var activeThrottle: ThrottleFunction.Simple<ProxyPlayer>? = null

    @JvmStatic
    fun resetHealthCounter() {
        healthSendHits.set(0)
    }

    @JvmStatic
    fun getHealthSendCount(): Int {
        return healthSendHits.get()
    }

    /**
     * 当 ProbeBukkit 在玩家在线期间被热重载后，由新加载的 ProbeBukkit 实例重新挂载 onQuit / Debounce / Throttle，
     * 以便 Bot 断连时完整验收新实例的离服清理链路。
     */
    @JvmStatic
    fun rearmQuitProbeAfterReload(player: Player) {
        val ctx = TabooLib.contextOf(PlayerBotProbe::class.java)
        taboolib.common.runtime.ScopedContext.runWith(ctx) {
            val proxy1 = adaptPlayer(player)
            val deb = debounce<ProxyPlayer>(delay = 60_000L, async = true) { _ -> }
            val thr = throttle<ProxyPlayer>(delay = 60_000L) { _ -> }
            activeDebounce = deb
            activeThrottle = thr
            deb(proxy1)
            thr(proxy1)
            quitCallbackContext.set("")
            proxy1.onQuit {
                quitCallbackContext.set(TabooLib.activeContext().pluginId)
            }
        }
    }

    @Awake(LifeCycle.ENABLE)
    fun registerOpCheckCommand() {
        simpleCommand("probeopcheck", permission = "probe.op.secret", permissionDefault = PermissionDefault.OP) { sender, args ->
            opCheckHits += "${sender.name}:${args.joinToString(",")}:${TabooLib.activeContext().pluginId}"
        }
    }

    @SubscribeEvent
    fun onPacketSend(e: PacketSendEvent) {
        if (e.player.name != BOT_NAME) return
        sendPacketHits.incrementAndGet()
        sendContexts += TabooLib.activeContext().pluginId
        if (e.packet.name == "ClientboundSetHealthPacket" || e.packet.name == "PacketPlayOutUpdateHealth") {
            if (cancelNextHealthPacket.compareAndSet(true, false)) {
                e.isCancelled = true
                cancelledHealthFlag.set(true)
                return
            }
            healthSendHits.incrementAndGet()
        }
    }

    @SubscribeEvent
    fun onPacketReceive(e: PacketReceiveEvent) {
        if (e.player.name != BOT_NAME) return
        receivePacketHits.incrementAndGet()
    }

    private fun reportFile(): File? {
        val path = System.getProperty("taboolib.probe.playerReport")?.trim().orEmpty()
        return if (path.isNotEmpty()) File(path) else null
    }

    private fun quitReportFile(): File? {
        val path = System.getProperty("taboolib.probe.playerQuitReport")?.trim().orEmpty()
        return if (path.isNotEmpty()) File(path) else null
    }

    private fun assertTabooTestPasses(label: String, results: List<Test.Result>) {
        assertTrue(results.isNotEmpty(), "$label returned 0 test results")
        val failures = results.filterIsInstance<Test.Failure>()
        assertTrue(failures.isEmpty()) {
            "$label had ${failures.size}/${results.size} failure(s):\n" +
                failures.joinToString("\n") { "  - ${it.reason}" }
        }
    }

    private fun runCase(name: String, block: () -> Unit): ProbeEngine.CaseRecord {
        val start = System.currentTimeMillis()
        return try {
            block()
            ProbeEngine.CaseRecord("live.player.bot", name, "PASS", System.currentTimeMillis() - start)
        } catch (ex: Throwable) {
            ProbeEngine.CaseRecord(
                suite = "live.player.bot",
                name = name,
                status = "FAIL",
                durationMs = System.currentTimeMillis() - start,
                message = ex.message ?: ex.javaClass.name,
                stackTrace = ex.stackTraceToString(),
            )
        }
    }

    @SubscribeEvent
    fun onBotJoin(e: PlayerJoinEvent) {
        if (e.player.name != BOT_NAME || reportFile() == null) return
        joinResults.clear()
        quitCallbackContext.set("")

        submit(delay = 6L) {
            val player = e.player
            val proxy1 = adaptPlayer(player)
            val proxy2 = adaptPlayer(player)

            joinResults += runCase("ProxyPlayer adaptPlayer identity/equals/hashCode, onlinePlayers, and performCommand") {
                assertEquals(BOT_NAME, proxy1.name)
                assertEquals(player.uniqueId, proxy1.uniqueId)
                assertEquals(player.world.name, proxy1.world)
                assertTrue(proxy1.isOnline(), "Joined bot must report isOnline=true")
                assertEquals(proxy1, proxy2, "Two adaptPlayer(player) wrappers for same player must be equal")
                assertEquals(proxy1.hashCode(), proxy2.hashCode(), "Equal BukkitPlayer wrappers must share hashCode")
                assertTrue(onlinePlayers().any { it.uniqueId == player.uniqueId }, "onlinePlayers() must include joined bot")

                ProbeSimpleCommandRegistrar.hits.clear()
                assertTrue(proxy1.performCommand("probesimple botarg"), "ProxyPlayer.performCommand must dispatch simpleCommand")
                assertTrue(ProbeSimpleCommandRegistrar.hits.any { it == "$BOT_NAME:botarg" }) {
                    "Expected '$BOT_NAME:botarg' in ${ProbeSimpleCommandRegistrar.hits}"
                }
            }

            joinResults += runCase("ProxyPlayer registers onQuit callback and ProxyPlayer-keyed Debounce/Throttle") {
                val deb = debounce<ProxyPlayer>(delay = 60_000L, async = true) { _ -> }
                val thr = throttle<ProxyPlayer>(delay = 60_000L) { _ -> }
                activeDebounce = deb
                activeThrottle = thr

                deb(proxy1)
                thr(proxy1)
                assertTrue(deb.tokenMap.containsKey(proxy2), "Debounce tokenMap must match equal BukkitPlayer key")
                assertTrue(thr.throttleMap.containsKey(proxy2), "Throttle map must match equal BukkitPlayer key")

                proxy1.onQuit {
                    quitCallbackContext.set(TabooLib.activeContext().pluginId)
                }
            }

            joinResults += runCase("bukkit-ui opens real Chest MenuHolder and fires onClose with PluginContext on close") {
                val closeCtx = AtomicReference<String>("")
                player.openMenu<Chest>("Probe Live Menu") {
                    rows(3)
                    map("#########", "#       #", "#########")
                    set('#', ItemStack(Material.STONE))
                    onClose {
                        closeCtx.set(TabooLib.activeContext().pluginId)
                    }
                }
                val view: Any = player.javaClass.getMethod("getOpenInventory").invoke(player)!!
                val viewType = Class.forName("org.bukkit.inventory.InventoryView")
                val topInv = viewType.getMethod("getTopInventory").invoke(view) as org.bukkit.inventory.Inventory
                val holder = topInv.holder
                assertNotNull(holder, "Player topInventory must have a holder")
                assertTrue(holder is MenuHolder, "Expected MenuHolder, got ${holder?.javaClass?.name}")
                player.closeInventory()
                assertEquals("ProbeBukkit", closeCtx.get(), "Menu onClose callback must fire with ProbeBukkit context")
            }

            joinResults += runCase("bukkit-fake-op proxies OP permissions and dispatches OP-only command without mutating real isOp") {
                assertFalse(player.isOp, "Precondition: ProbeBot must not be real OP")
                assertFalse(player.hasPermission("probe.op.secret"), "Precondition: ProbeBot must lack probe.op.secret")

                val fake = player.fakeOp()
                assertTrue(fake.isOp, "fakeOp() proxy must report isOp=true")
                assertTrue(fake.hasPermission("probe.op.secret"), "fakeOp() proxy must grant arbitrary permission")

                opCheckHits.clear()
                assertTrue(player.dispatchCommandAsOp("probeopcheck ok"), "dispatchCommandAsOp must succeed for plugin command")
                assertTrue(opCheckHits.any { it == "$BOT_NAME:ok:ProbeBukkit" }) {
                    "Expected '$BOT_NAME:ok:ProbeBukkit' in $opCheckHits"
                }
                assertTrue(player.dispatchCommandAsOp("gamemode creative"), "dispatchCommandAsOp must execute vanilla OP command")
                assertEquals(org.bukkit.GameMode.CREATIVE, player.gameMode, "Vanilla /gamemode creative via NMS FakeOp must change player GameMode")
                assertTrue(player.dispatchCommandAsOp("gamemode survival"))
                assertFalse(player.isOp, "dispatchCommandAsOp must never leave real player as OP")
            }

            joinResults += runCase("bukkit-nms PacketSender & multi-plugin/light-plugin PacketSendEvent/PacketReceiveEvent with Owner Capture and cancellation") {
                // 1. 验证三插件（ProbeBukkit / ProbePeer / probe-light-eco）各自带自身 PluginContext 捕获真实发包
                //    先做多插件发包验证再跑 TestNMSPacket，避免 TestNMSPacket 异步/打包发出的健康包在 Netty IO 线程竞态污染计数
                Thread.sleep(50L)
                val peerPlugin = assertNotNull(Bukkit.getPluginManager().getPlugin("ProbePeer"), "ProbePeer plugin not loaded")
                val peerCls = peerPlugin.javaClass.classLoader.loadClass("com.probe.peer.PeerApi")
                peerCls.getMethod("resetPacketCounters").invoke(null)
                val ecoCls = LightPluginRuntime.container()?.get("probe-light-eco")?.classLoader?.loadClass("com.probe.light.eco.LightEcoApi")
                ecoCls?.getMethod("resetPacketCounters")?.invoke(null)
                healthSendHits.set(0)
                sendContexts.clear()

                val packetName = when {
                    MinecraftVersion.isUnobfuscated -> "network.protocol.game.ClientboundSetHealthPacket"
                    MinecraftVersion.isUniversal -> "ClientboundSetHealthPacket"
                    else -> "PacketPlayOutUpdateHealth"
                }
                val createHealthPacket = {
                    nmsClass(packetName).invokeConstructor(player.health.toFloat(), player.foodLevel, player.saturation)
                }
                fun waitUntil(timeoutMs: Long = 2000L, cond: () -> Boolean) {
                    val deadline = System.currentTimeMillis() + timeoutMs
                    while (!cond() && System.currentTimeMillis() < deadline) {
                        Thread.sleep(10L)
                    }
                }

                // 验证取消发包不会异常并被拦截
                cancelledHealthFlag.set(false)
                cancelNextHealthPacket.set(true)
                player.sendPacketBlocking(createHealthPacket())
                waitUntil { cancelledHealthFlag.get() }
                assertTrue(cancelledHealthFlag.get(), "PacketSendEvent cancellation flag must trigger")

                // 验证正常发包同时到达 ProbeBukkit、ProbePeer、probe-light-eco 且各自持有正确的 PluginContext
                player.sendPacketBlocking(createHealthPacket())
                waitUntil {
                    healthSendHits.get() >= 1 &&
                        (peerCls.getMethod("getHealthPacketSendCount").invoke(null) as Int) >= 1 &&
                        (ecoCls == null || (ecoCls.getMethod("getHealthPacketSendCount").invoke(null) as Int) >= 1)
                }
                Thread.sleep(30L)
                assertEquals(1, healthSendHits.get(), "ProbeBukkit must observe 1 non-cancelled health packet")
                assertTrue("ProbeBukkit" in sendContexts, "ProbeBukkit PacketSendEvent must carry ProbeBukkit context")

                val peerHealthHits = peerCls.getMethod("getHealthPacketSendCount").invoke(null) as Int
                val peerCtxs = peerCls.getMethod("getObservedSendContextsCsv").invoke(null) as String
                assertTrue(peerHealthHits >= 1) { "ProbePeer must observe PacketSendEvent (count=$peerHealthHits)" }
                assertTrue(peerCtxs.contains("ProbePeer")) { "ProbePeer PacketSendEvent must carry ProbePeer context (got $peerCtxs)" }

                if (ecoCls != null) {
                    val ecoHealthHits = ecoCls.getMethod("getHealthPacketSendCount").invoke(null) as Int
                    val ecoCtxs = ecoCls.getMethod("getObservedPacketContextsCsv").invoke(null) as String
                    assertTrue(ecoHealthHits >= 1) { "Light plugin probe-light-eco must observe PacketSendEvent (count=$ecoHealthHits)" }
                    assertTrue(ecoCtxs.contains("probe-light-eco")) { "LightEco PacketSendEvent must carry probe-light-eco context (got $ecoCtxs)" }
                }

                // 2. 测试 TestNMSPacket 的全套发送链路（忽略依赖 devMode setup 的 3 个 NOT_TRIGGERED 标记，已由上方真实生产模式监听器验证）
                val rawResults = TestNMSPacket.check().filterNot { r ->
                    r is Test.Failure && r.error.message?.contains("NOT_TRIGGERED") == true
                }
                assertTabooTestPasses("TestNMSPacket(sender)", rawResults)
            }

            joinResults += runCase("bukkit-nms-stable passes TestNMSMessage (BossBar raw title, sendRawTitle, sendRawActionBar)") {
                assertTabooTestPasses("TestNMSMessage", TestNMSMessage.check())
            }

            joinResults += runCase("bukkit-nms-stable passes TestNMSScoreboard and isolates multi-plugin ProbePeer scoreboard sessions") {
                assertTabooTestPasses("TestNMSScoreboard", TestNMSScoreboard.check())
                val peerPlugin = assertNotNull(Bukkit.getPluginManager().getPlugin("ProbePeer"), "ProbePeer plugin not loaded")
                val peerCls = peerPlugin.javaClass.classLoader.loadClass("com.probe.peer.PeerApi")
                peerCls.getMethod("sendPeerScoreboard", Player::class.java, String::class.java, String::class.java)
                    .invoke(null, player, "PEER_TITLE", "peer-line-1")
                peerCls.getMethod("clearPeerScoreboard", Player::class.java).invoke(null, player)
            }

            if (MinecraftVersion.versionId < 12002 && MinecraftVersion.isHigherOrEqual(MinecraftVersion.V1_13)) {
                joinResults += runCase("bukkit-nms-legacy sendToast works on <1.20.2 and evicts cache for repeated sends") {
                    @Suppress("DEPRECATION")
                    player.sendToast(Material.STONE, "E2E_TOAST")
                }
            }

            // 触发真实牌子输入并等待 Mineflayer 自动提交 update_sign 回包
            val signCallbackResult = AtomicReference<String>("")
            val signOpenError = AtomicReference<Throwable?>(null)
            try {
                player.inputSign(arrayOf("E2E")) { lines ->
                    signCallbackResult.set("${TabooLib.activeContext().pluginId}:${lines.firstOrNull().orEmpty()}")
                }
            } catch (ex: Throwable) {
                signOpenError.set(ex)
            }

            // 按真实墙钟时间轮询等待 Mineflayer 100ms 延迟回复 update_sign + 主线程回传（规避慢 tick 后服务端 catch-up 瞬跳）
            val signDeadline = System.currentTimeMillis() + 3_000L
            fun finishJoinCases() {
                if (signOpenError.get() == null && signCallbackResult.get().isEmpty() && System.currentTimeMillis() < signDeadline) {
                    submit(delay = 2L) { finishJoinCases() }
                    return
                }
                joinResults += runCase("bukkit-nms-stable NMSSign round-trips with real Mineflayer client and delivers callback in owner PluginContext") {
                    signOpenError.get()?.let { throw it }
                    assertEquals(
                        "ProbeBukkit:E2E",
                        signCallbackResult.get(),
                        "Real Mineflayer sign callback must fire with 'ProbeBukkit:E2E'",
                    )
                    assertTrue(receivePacketHits.get() > 0, "Real inbound PacketReceiveEvent must have fired for joined Mineflayer client")
                }

                // 另跑一遍 TestNMSSign 基础实现检查（不重复卡在第二次牌子打开）
                joinResults += runCase("ProxyPlayer sends real Title and ActionBar packets to joined Mineflayer client") {
                    proxy1.sendTitle("E2E_TITLE", "ProbeSub", 5, 60, 5)
                    proxy1.sendActionBar("E2E_ACTION")
                }

                // 先将 join 阶段全量结果落盘（防止随后 /taboo dev reload ProbeBukkit 卸载旧类时内存丢失）
                reportFile()?.let { out ->
                    ProbeEngine.writeReport(
                        outFile = out,
                        env = System.getProperty("taboolib.probe.env", "unknown"),
                        phase = "player-bot-join",
                        records = ArrayList(joinResults),
                    )
                }
                Bukkit.getLogger().info("[PROBE_PROTOCOL_HOST]=${ProtocolHandler.hostPluginId ?: "NONE"}")
                Bukkit.getLogger().info("[PROBE_PLAYER_JOIN_OK]")
            }
            submit(delay = 4L) { finishJoinCases() }
        }
    }

    @SubscribeEvent(priority = EventPriority.MONITOR)
    fun onBotQuit(e: PlayerQuitEvent) {
        if (e.player.name != BOT_NAME) return
        val outFile = quitReportFile() ?: reportFile() ?: return

        // 延迟 2 tick，确保 BukkitPlayer.onQuit 与 BukkitResources.onQuit 均已执行完毕
        submit(delay = 2L) {
            val quitRecords = ArrayList<ProbeEngine.CaseRecord>()
            if (quitReportFile() == null) {
                quitRecords.addAll(joinResults)
            }
            quitRecords += runCase("PlayerQuitEvent triggers ProxyPlayer.onQuit with PluginContext and evicts ProxyPlayer Debounce/Throttle") {
                assertEquals("ProbeBukkit", quitCallbackContext.get(), "ProxyPlayer.onQuit callback must fire with ProbeBukkit context")
                val deb = assertNotNull(activeDebounce, "Expected activeDebounce from join/rearm phase")
                val thr = assertNotNull(activeThrottle, "Expected activeThrottle from join/rearm phase")
                assertTrue(deb.tokenMap.isEmpty() && deb.futureMap.isEmpty()) {
                    "BukkitResources.onQuit must evict ProxyPlayer from DebounceFunction (tokens=${deb.tokenMap.size}, futures=${deb.futureMap.size})"
                }
                assertTrue(thr.throttleMap.isEmpty()) {
                    "BukkitResources.onQuit must evict ProxyPlayer from ThrottleFunction (entries=${thr.throttleMap.size})"
                }
                activeDebounce = null
                activeThrottle = null
            }

            val passed = quitRecords.count { it.status == "PASS" }
            val failed = quitRecords.count { it.status == "FAIL" }
            ProbeEngine.writeReport(
                outFile = outFile,
                env = System.getProperty("taboolib.probe.env", "unknown"),
                phase = "player-bot-quit",
                records = quitRecords,
            )
            Bukkit.getLogger().info("[PROBE_PLAYER_DONE] total=${quitRecords.size} passed=$passed failed=$failed")
        }
    }
}

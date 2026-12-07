package com.probe.light.eco

import org.bukkit.event.server.RemoteServerCommandEvent
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.platform.Awake
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.command.simpleCommand
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.getDataFolder
import taboolib.common.platform.function.submitAsync
import taboolib.module.kether.KetherParser
import taboolib.module.kether.actionFuture
import taboolib.module.kether.actionNow
import taboolib.module.kether.scriptParser
import taboolib.module.nms.PacketSendEvent
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger

/**
 * 真实轻插件 1（无依赖）：
 * - 提供经济 API 给下游轻插件 probe-light-shop；
 * - 注册真实 Bukkit @SubscribeEvent 监听、独立 simpleCommand、独立数据目录、Kether 动作、同名 nmsProxy 与 PacketSendEvent；
 * - 通过原地改写 RemoteServerCommandEvent.command 检测跨 ClassLoader 重载/卸载是否残留旧监听器。
 */
object LightEcoApi {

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
    var disabled: Boolean = false

    @JvmStatic
    val commandHits = AtomicInteger(0)

    @JvmStatic
    val eventHits = AtomicInteger(0)

    @JvmStatic
    val packetHealthSendHits = AtomicInteger(0)

    @JvmStatic
    val observedPacketContexts = CopyOnWriteArraySet<String>()

    @JvmStatic
    fun balanceOf(player: String): Int = 1000 + player.length

    @JvmStatic
    fun getEventHitCount(): Int = eventHits.get()

    @JvmStatic
    fun getCommandHitCount(): Int = commandHits.get()

    @JvmStatic
    fun sharedNmsProxyTag(): String = LightEcoNmsProxy.call()

    @JvmStatic
    fun resetPacketCounters() {
        packetHealthSendHits.set(0)
        observedPacketContexts.clear()
    }

    @JvmStatic
    fun getHealthPacketSendCount(): Int = packetHealthSendHits.get()

    @JvmStatic
    fun getObservedPacketContextsCsv(): String = observedPacketContexts.sorted().joinToString(",")

    @Awake(LifeCycle.ENABLE)
    fun onEnable() {
        loadOrderSeq = System.nanoTime()
        activePluginId = TabooLib.activeContext().pluginId
        dataFolderPath = getDataFolder().absolutePath
        disabled = false
        simpleCommand("lighteco", permissionDefault = PermissionDefault.TRUE) { _, _ ->
            commandHits.incrementAndGet()
        }
    }

    @Awake(LifeCycle.DISABLE)
    fun onDisable() {
        disabled = true
    }

    @SubscribeEvent
    fun onProbePing(event: RemoteServerCommandEvent) {
        if (event.command.startsWith("eco-ping:")) {
            eventHits.incrementAndGet()
            event.command = "${event.command}|eco"
        }
    }

    @SubscribeEvent
    fun onPacketSend(event: PacketSendEvent) {
        if (event.packet.name == "ClientboundSetHealthPacket" || event.packet.name == "PacketPlayOutUpdateHealth") {
            packetHealthSendHits.incrementAndGet()
            observedPacketContexts += TabooLib.activeContext().pluginId
        }
    }

    @KetherParser(["eco_owner"], namespace = "eco_ns")
    fun ecoOwnerParser() = scriptParser {
        actionNow {
            "eco:${TabooLib.activeContext().pluginId}"
        }
    }

    @KetherParser(["eco_async"], namespace = "eco_ns")
    fun ecoAsyncParser() = scriptParser {
        actionFuture { f ->
            submitAsync {
                Thread.sleep(20L)
                f.complete("eco-async:${TabooLib.activeContext().pluginId}")
            }
        }
    }
}

package com.probe.bukkit.common

import org.bukkit.Bukkit
import org.bukkit.event.Cancellable
import org.bukkit.event.Event
import org.bukkit.event.HandlerList
import taboolib.common.event.CancelableInternalEvent
import taboolib.common.event.InternalEventBus
import taboolib.common.platform.event.EventPriority
import taboolib.common.platform.event.OptionalEvent
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.registerBukkitListener
import taboolib.common.platform.function.unregisterListener
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite

class ProbeCustomBukkitEvent(val payload: String) : Event(), Cancellable {
    private var cancelled = false
    override fun isCancelled(): Boolean = cancelled
    override fun setCancelled(cancel: Boolean) { cancelled = cancel }
    override fun getHandlers(): HandlerList = HANDLERS

    companion object {
        private val HANDLERS = HandlerList()
        @JvmStatic
        fun getHandlerList(): HandlerList = HANDLERS
    }
}

class ProbeInternalEvent(val payload: String) : CancelableInternalEvent()

object ProbeEventSubscribers {
    val bukkitTrace = ArrayList<String>()

    @SubscribeEvent(priority = EventPriority.LOW)
    fun onLow(e: ProbeCustomBukkitEvent) {
        bukkitTrace += "LOW:${e.payload}"
        e.isCancelled = true
    }

    @SubscribeEvent(priority = EventPriority.NORMAL, ignoreCancelled = true)
    fun onNormalIgnored(@Suppress("UNUSED_PARAMETER") e: ProbeCustomBukkitEvent) {
        bukkitTrace += "NORMAL_IGNORED"
    }

    val optionalTrace = ArrayList<String>()

    @SubscribeEvent(priority = EventPriority.HIGH, ignoreCancelled = false)
    fun onHigh(e: ProbeCustomBukkitEvent) {
        bukkitTrace += "HIGH:${e.payload}"
    }

    @SubscribeEvent(bind = "com.probe.peer.PeerSoftBukkitEvent")
    fun onPeerSoftEvent(e: OptionalEvent) {
        val current = e.read<String>("tag") ?: "null"
        optionalTrace += "OPT:$current"
        e.write("tag", "$current:seen")
    }

    @SubscribeEvent(bind = "com.nonexistent.PhantomBukkitEvent")
    fun onMissingSoftEvent(@Suppress("UNUSED_PARAMETER") e: OptionalEvent) {
        optionalTrace += "SHOULD_NEVER_FIRE"
    }
}

@LiveTestSuite("common.platform.event", order = 30)
object EventBusLiveSuite : LiveSuite {

    @LiveCase("dispatches @SubscribeEvent on real Bukkit PluginManager in priority order with cancellation")
    fun subscribeEventOnRealBukkit() {
        ProbeEventSubscribers.bukkitTrace.clear()
        val event = ProbeCustomBukkitEvent("ping")
        Bukkit.getPluginManager().callEvent(event)
        assertTrue(event.isCancelled)
        assertEquals(listOf("LOW:ping", "HIGH:ping"), ProbeEventSubscribers.bukkitTrace)
    }

    @LiveCase("registers and unregisters dynamic Bukkit listener cleanly")
    fun dynamicBukkitListenerLifecycle() {
        var hits = 0
        val listener = registerBukkitListener(ProbeCustomBukkitEvent::class.java, EventPriority.MONITOR, ignoreCancelled = false) {
            hits++
        }
        Bukkit.getPluginManager().callEvent(ProbeCustomBukkitEvent("first"))
        assertEquals(1, hits)
        unregisterListener(listener)
        Bukkit.getPluginManager().callEvent(ProbeCustomBukkitEvent("second"))
        assertEquals(1, hits)
    }

    @LiveCase("dispatches InternalEventBus inside real server with cancellation semantics")
    fun internalEventBus() {
        val trace = ArrayList<String>()
        val l1 = InternalEventBus.listen(ProbeInternalEvent::class.java, priority = 0, ignoreCancelled = false) {
            trace += "p0:${it.payload}"
            it.isCancelled = true
        }
        val l2 = InternalEventBus.listen(ProbeInternalEvent::class.java, priority = 1, ignoreCancelled = true) {
            trace += "skipped"
        }
        try {
            val ev = ProbeInternalEvent("ok")
            ev.call()
            assertTrue(ev.isCancelled)
            assertEquals(listOf("p0:ok"), trace)
        } finally {
            l1.cancel()
            l2.cancel()
        }
    }

    @LiveCase("@SubscribeEvent(bind) resolves cross-plugin Bukkit event via OptionalEvent and skips missing event classes")
    fun optionalEventCrossPluginBinding() {
        ProbeEventSubscribers.optionalTrace.clear()
        val peerApi = Class.forName("com.probe.peer.PeerApi")
        val updatedTag = peerApi.getMethod("fireSoftBukkitEvent", String::class.java).invoke(null, "soft-ping") as String
        assertEquals("soft-ping:seen", updatedTag)
        assertEquals(listOf("OPT:soft-ping"), ProbeEventSubscribers.optionalTrace)
    }
}

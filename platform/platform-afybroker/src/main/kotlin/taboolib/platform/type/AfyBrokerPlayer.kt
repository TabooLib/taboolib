package taboolib.platform.type

import net.afyer.afybroker.core.message.SendPlayerMessageMessage
import net.afyer.afybroker.core.message.SendPlayerTitleMessage
import net.afyer.afybroker.server.event.PlayerProxyLogoutEvent
import net.afyer.afybroker.server.proxy.BrokerPlayer
import taboolib.common.TabooLib
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.ProxyGameMode
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.warning
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.Location
import taboolib.common.util.Vector
import taboolib.platform.AfyBrokerRuntime
import java.net.InetSocketAddress
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * TabooLib
 * taboolib.platform.type.AfyBrokerPlayer
 *
 * @author Ling556
 * @since 2024/5/09 23:51
 */
class AfyBrokerPlayer(val player: BrokerPlayer) : ProxyPlayer {

    override val origin: Any
        get() = player

    override val name: String
        get() = player.name

    override val address: InetSocketAddress
        get() = error("Unsupported")

    override val uniqueId: UUID
        get() = player.uniqueId

    override val ping: Int
        get() = error("Unsupported")

    override val locale: String
        get() = error("Unsupported")

    override val world: String
        get() = error("Unsupported")

    override val location: Location
        get() = error("Unsupported")

    override var isOp: Boolean
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var compassTarget: Location
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var bedSpawnLocation: Location?
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var displayName: String?
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var playerListName: String?
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var gameMode: ProxyGameMode
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override val isSneaking: Boolean
        get() = error("Unsupported")

    override val isSprinting: Boolean
        get() = error("Unsupported")

    override val isBlocking: Boolean
        get() = error("Unsupported")

    override var isGliding: Boolean
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var isGlowing: Boolean
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var isSwimming: Boolean
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override val isRiptiding: Boolean
        get() = error("Unsupported")

    override val isSleeping: Boolean
        get() = error("Unsupported")

    override val sleepTicks: Int
        get() = error("Unsupported")

    override var isSleepingIgnored: Boolean
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override val isDead: Boolean
        get() = error("Unsupported")

    override val isConversing: Boolean
        get() = error("Unsupported")

    override val isLeashed: Boolean
        get() = error("Unsupported")

    override val isOnGround: Boolean
        get() = error("Unsupported")

    override val isInsideVehicle: Boolean
        get() = error("Unsupported")

    override var hasGravity: Boolean
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override val attackCooldown: Int
        get() = error("Unsupported")

    override var playerTime: Long
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override val firstPlayed: Long
        get() = error("Unsupported")

    override val lastPlayed: Long
        get() = error("Unsupported")

    override var absorptionAmount: Double
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var noDamageTicks: Int
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var remainingAir: Int
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override val maximumAir: Int
        get() = error("Unsupported")

    override var level: Int
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var exp: Float
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var exhaustion: Float
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var saturation: Float
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var foodLevel: Int
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var health: Double
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var maxHealth: Double
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var allowFlight: Boolean
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var isFlying: Boolean
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var flySpeed: Float
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override var walkSpeed: Float
        get() = error("Unsupported")
        set(_) {
            error("Unsupported")
        }

    override val pose: String
        get() = error("Unsupported")

    override val facing: String
        get() = error("Unsupported")

    override fun isOnline(): Boolean {
        return AfyBrokerRuntime.brokerServer(TabooLib.activeContextOrNull()).playerManager.getPlayer(player.uniqueId) != null
    }

    override fun kick(message: String?) {
        try {
            player.kick(message)
        } catch (ex: Exception) {
            warning(ex)
        }
    }

    override fun chat(message: String) {
        error("Unsupported")
    }

    override fun playSound(location: Location, sound: String, volume: Float, pitch: Float) {
        error("Unsupported")
    }

    override fun playSoundResource(location: Location, sound: String, volume: Float, pitch: Float) {
        error("Unsupported")
    }

    override fun sendTitle(title: String?, subtitle: String?, fadein: Int, stay: Int, fadeout: Int) {
        val msg = SendPlayerTitleMessage()
                .setName(player.name)
                .setTitle(title)
                .setSubtitle(subtitle)
                .setFadein(fadein)
                .setStay(stay).setFadeout(fadeout)
        try {
            player.server?.oneway(msg)
        } catch (ex: Exception) {
            warning(ex)
        }
    }

    override fun sendActionBar(message: String) {
        error("Unsupported")
    }

    override fun sendMessage(message: String) {
        val msg = SendPlayerMessageMessage().setUniqueId(player.uniqueId).setMessage(message)
        try {
            player.server?.oneway(msg)
        } catch (ex: Exception) {
            warning(ex)
        }
    }

    override fun sendRawMessage(message: String) {
        error("Unsupported")
    }

    override fun sendParticle(particle: String, location: Location, offset: Vector, count: Int, speed: Double, data: Any?) {
        error("Unsupported")
    }

    override fun performCommand(command: String): Boolean {
        error("Unsupported")
    }

    override fun hasPermission(permission: String): Boolean {
        error("Unsupported")
    }

    override fun teleport(location: Location) {
        error("Unsupported")
    }

    override fun giveExp(exp: Int) {
        error("Unsupported")
    }

    override fun onQuit(callback: Runnable) {
        val id = player.uniqueId
        val ownerCtx = ScopedContext.currentOrNull()
        if (ownerCtx != null && ownerCtx.isClosed) {
            return
        }
        val entry = QuitEntry(ownerCtx, callback)
        val set = quitCallbacks.computeIfAbsent(id) { CopyOnWriteArraySet() }
        set += entry
        if (ownerCtx != null && ownerCtx.putIfAbsent(QUIT_CLEANUP_KEY, java.lang.Boolean.TRUE) == null) {
            ownerCtx.registerCloseableOnce(QUIT_CLEANUP_KEY, AutoCloseable {
                cleanupQuitCallbacks(ownerCtx)
            })
        }
        if (ownerCtx != null && ownerCtx.isClosed) {
            set.remove(entry)
            if (set.isEmpty()) {
                quitCallbacks.remove(id, set)
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        return other is AfyBrokerPlayer && player.uniqueId == other.player.uniqueId
    }

    override fun hashCode(): Int {
        return player.uniqueId.hashCode()
    }

    private class QuitEntry(
        val ownerCtx: PluginContext?,
        val callback: Runnable,
    )

    @PlatformSide(Platform.AFYBROKER)
    companion object {

        private val QUIT_CLEANUP_KEY = taboolib.common.runtime.ContextKey.of<Boolean>("AfyBrokerPlayer.quitCleanup")

        private val quitCallbacks = ConcurrentHashMap<UUID, CopyOnWriteArraySet<QuitEntry>>()

        private fun cleanupQuitCallbacks(ownerCtx: PluginContext) {
            quitCallbacks.entries.removeIf { (_, entries) ->
                entries.removeIf { it.ownerCtx === ownerCtx }
                entries.isEmpty()
            }
        }

        @KernelScoped
        @SubscribeEvent
        internal fun onQuit(e: PlayerProxyLogoutEvent) {
            val entries = quitCallbacks.remove(e.player.uniqueId) ?: return
            for (entry in entries) {
                val ctx = entry.ownerCtx
                if (ctx == null) {
                    entry.callback.run()
                } else if (!ctx.isClosed) {
                    ScopedContext.runWith(ctx) {
                        entry.callback.run()
                    }
                }
            }
        }
    }
}
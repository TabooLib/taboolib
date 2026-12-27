package taboolib.platform.type

import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import net.kyori.adventure.key.Key
import net.kyori.adventure.sound.Sound
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer
import net.kyori.adventure.title.Title
import taboolib.common.TabooLib
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.ProxyGameMode
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.util.Location
import taboolib.common.util.Vector
import taboolib.platform.VelocityRuntime
import java.net.InetSocketAddress
import java.time.Duration
import java.util.*
import java.util.concurrent.CopyOnWriteArraySet

/**
 * TabooLib
 * taboolib.platform.type.VelocityPlayer
 *
 * @author CziSKY
 * @since 2021/6/21 13:41
 */
class VelocityPlayer @JvmOverloads constructor(
    val player: Player,
    private val proxyServer: ProxyServer? = null,
) : ProxyPlayer {

    override val origin: Any
        get() = player

    override val name: String
        get() = player.username

    override val address: InetSocketAddress?
        get() = player.remoteAddress

    override val uniqueId: UUID
        get() = player.uniqueId

    override val ping: Int
        get() = player.ping.toInt()

    override val locale: String
        get() = (player.effectiveLocale ?: Locale.getDefault()).displayName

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
        return (proxyServer ?: VelocityRuntime.proxyServer(TabooLib.activeContextOrNull())).getPlayer(player.uniqueId).isPresent
    }

    override fun kick(message: String?) {
        player.disconnect(Component.text(message ?: ""))
    }

    override fun chat(message: String) {
        player.spoofChatInput(message)
    }

    // TODO: 2021/7/11 可能存在争议的写法
    override fun playSound(location: Location, sound: String, volume: Float, pitch: Float) {
        player.playSound(Sound.sound(Key.key(sound), Sound.Source.MASTER, volume, pitch), location.x, location.y, location.z)
    }

    override fun playSoundResource(location: Location, sound: String, volume: Float, pitch: Float) {
        playSound(location, sound, volume, pitch)
    }

    override fun sendTitle(title: String?, subtitle: String?, fadein: Int, stay: Int, fadeout: Int) {
        player.showTitle(
            Title.title(
                Component.text(title ?: ""),
                Component.text(subtitle ?: ""),
                Title.Times.of(
                    Duration.ofMillis(fadein * 50L),
                    Duration.ofMillis(stay * 50L),
                    Duration.ofMillis(fadeout * 50L)
                )
            )
        )
    }

    override fun sendActionBar(message: String) {
        player.sendActionBar(Component.text(message))
    }

    override fun sendMessage(message: String) {
        player.sendMessage(Component.text(message))
    }

    // 2021/7/6 Velocity Raw Message
    override fun sendRawMessage(message: String) {
        player.sendMessage(GsonComponentSerializer.gson().deserialize(message))
    }

    override fun sendParticle(particle: String, location: Location, offset: Vector, count: Int, speed: Double, data: Any?) {
        error("Unsupported")
    }

    override fun performCommand(command: String): Boolean {
        (proxyServer ?: VelocityRuntime.proxyServer()).commandManager.executeAsync(player, command)
        return true
    }

    override fun hasPermission(permission: String): Boolean {
        return player.hasPermission(permission)
    }

    override fun teleport(location: Location) {
        error("Unsupported")
    }

    override fun giveExp(exp: Int) {
        error("Unsupported")
    }

    override fun onQuit(callback: Runnable) {
        val id = player.uniqueId
        val ownerCtx = taboolib.common.runtime.ScopedContext.currentOrNull()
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
        return other is VelocityPlayer && player.uniqueId == other.player.uniqueId
    }

    override fun hashCode(): Int {
        return player.uniqueId.hashCode()
    }

    private class QuitEntry(
        val ownerCtx: taboolib.common.runtime.PluginContext?,
        val callback: Runnable,
    )

    @PlatformSide(Platform.VELOCITY)
    companion object {

        private val QUIT_CLEANUP_KEY = taboolib.common.runtime.ContextKey.of<Boolean>("VelocityPlayer.quitCleanup")

        private val quitCallbacks = java.util.concurrent.ConcurrentHashMap<UUID, CopyOnWriteArraySet<QuitEntry>>()

        private fun cleanupQuitCallbacks(ownerCtx: taboolib.common.runtime.PluginContext) {
            quitCallbacks.entries.removeIf { (_, entries) ->
                entries.removeIf { it.ownerCtx === ownerCtx }
                entries.isEmpty()
            }
        }

        @KernelScoped
        @SubscribeEvent
        internal fun onQuit(e: DisconnectEvent) {
            val entries = quitCallbacks.remove(e.player.uniqueId) ?: return
            for (entry in entries) {
                val ctx = entry.ownerCtx
                if (ctx == null) {
                    entry.callback.run()
                } else if (!ctx.isClosed) {
                    taboolib.common.runtime.ScopedContext.runWith(ctx) {
                        entry.callback.run()
                    }
                }
            }
        }
    }
}
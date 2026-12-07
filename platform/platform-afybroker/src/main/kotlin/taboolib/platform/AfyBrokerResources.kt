package taboolib.platform

import net.afyer.afybroker.server.event.PlayerProxyLogoutEvent
import net.afyer.afybroker.server.proxy.BrokerPlayer
import taboolib.common.function.DebounceFunction
import taboolib.common.function.ThrottleFunction
import taboolib.common.platform.Awake
import taboolib.common.platform.KernelScoped
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.adaptPlayer

@Awake
@KernelScoped
@PlatformSide(Platform.AFYBROKER)
internal object AfyBrokerResources {

    init {
        ThrottleFunction.registerGlobalType(BrokerPlayer::class.java)
        ThrottleFunction.registerGlobalType(ProxyPlayer::class.java)
        DebounceFunction.registerGlobalType(BrokerPlayer::class.java)
        DebounceFunction.registerGlobalType(ProxyPlayer::class.java)
    }

    @SubscribeEvent
    fun onQuit(e: PlayerProxyLogoutEvent) {
        ThrottleFunction.allThrottleFunctions.forEach {
            when (it.keyType) {
                BrokerPlayer::class.java -> it.removeKey(e.player)
                ProxyPlayer::class.java -> it.removeKey(adaptPlayer(e.player))
            }
        }
        DebounceFunction.allDebounceFunctions.forEach {
            when (it.keyType) {
                BrokerPlayer::class.java -> it.removeKey(e.player)
                ProxyPlayer::class.java -> it.removeKey(adaptPlayer(e.player))
            }
        }
    }
}

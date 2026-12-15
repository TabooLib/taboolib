package taboolib.module.nms

import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class HybridPlayerConnectionTest {

    private class PlayerConnection
    private open class ServerGamePacketListenerImpl
    private class CustomListener : ServerGamePacketListenerImpl()
    private class NetHandlerPlayServer
    private class UnrelatedConnection

    private class Player1201 {
        companion object {
            @JvmField val b = Any()
        }
        val c = PlayerConnection()
    }

    @Test
    fun `1_20_1 skips static logger and resolves c`() {
        val player = Player1201()
        assertSame(player.c, findHybridPlayerConnection(player, true))
    }

    @Test
    fun `1_18_2 still prefers b over c`() {
        val player = object {
            val b = PlayerConnection()
            val c = PlayerConnection()
        }
        assertSame(player.b, findHybridPlayerConnection(player, true))
    }

    @Test
    fun `unknown field mapping resolves inherited listener after invalid and null candidates`() {
        open class BasePlayer {
            val mapped = CustomListener()
        }
        val player = object : BasePlayer() {
            val connection = UnrelatedConnection()
            val b: PlayerConnection? = null
        }
        assertSame(player.mapped, findHybridPlayerConnection(player, true))
    }

    @Test
    fun `legacy mapping prefers playerConnection`() {
        val player = object {
            val connection = PlayerConnection()
            val playerConnection = NetHandlerPlayServer()
        }
        assertSame(player.playerConnection, findHybridPlayerConnection(player, false))
    }

    private class InvalidPlayer {
        companion object {
            @JvmField val b = PlayerConnection()
        }
        val connection = UnrelatedConnection()
    }

    @Test
    fun `neither static listeners nor misleading types can enter the cache`() {
        assertNull(findHybridPlayerConnection(InvalidPlayer(), true))
    }
}

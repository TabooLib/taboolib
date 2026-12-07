package taboolib.module.navigation

import org.bukkit.World
import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey

/**
 * Adyeshach
 * ink.ptms.adyeshach.impl.util.ChunkAccess
 *
 * @author 坏黑
 * @since 2022/6/28 14:29
 */
abstract class ChunkAccess {

    abstract fun isChunkLoaded(world: World, chunkX: Int, chunkZ: Int): Boolean

    companion object {

        private val CONTEXT_KEY = ContextKey.of<ChunkAccess>("ChunkAccess.instance")

        private val defaultInstance: ChunkAccess = object : ChunkAccess() {

            override fun isChunkLoaded(world: World, chunkX: Int, chunkZ: Int): Boolean {
                return world.isChunkLoaded(chunkX, chunkZ)
            }
        }

        @Volatile
        private var globalOverride: ChunkAccess? = null

        var instance: ChunkAccess
            get() = TabooLib.activeContextOrNull()?.get(CONTEXT_KEY) ?: globalOverride ?: defaultInstance
            set(value) {
                val ctx = TabooLib.activeContextOrNull() ?: TabooLib.contextOfOrNull(value.javaClass)
                if (ctx != null && !ctx.isClosed) {
                    ctx.put(CONTEXT_KEY, value)
                } else {
                    globalOverride = value
                }
            }
    }
}
package taboolib.module.navigation

import org.bukkit.block.Block
import org.bukkit.entity.Entity
import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.module.nms.nmsProxy

/**
 * Navigation
 * taboolib.module.navigation.NMS
 *
 * @author sky
 * @since 2021/2/21 11:57 下午
 */
abstract class NMS {

    abstract fun getBoundingBox(entity: Entity): BoundingBox?

    abstract fun getBoundingBox(block: Block): BoundingBox?

    abstract fun getBlockHeight(block: Block): Double

    abstract fun isDoorOpened(block: Block): Boolean

    abstract fun isTrapdoorOpen(block: Block): Boolean

    abstract fun isBottomSlab(block: Block): Boolean

    companion object {

        private val CONTEXT_KEY = ContextKey.of<NMS>("NavigationNMS.instance")

        private val defaultInstance: NMS = nmsProxy(NMS::class.java)

        @Volatile
        private var globalOverride: NMS? = null

        var instance: NMS
            get() = TabooLib.activeContextOrNull()?.get(CONTEXT_KEY) ?: globalOverride ?: defaultInstance
            set(value) {
                val ctx = TabooLib.activeContextOrNull() ?: TabooLib.contextOfOrNull(value.javaClass)
                if (ctx != null && !ctx.isClosed) {
                    ctx.put(CONTEXT_KEY, value)
                } else {
                    globalOverride = value
                }
            }

        @Deprecated("命名不规范", ReplaceWith("instance", "taboolib.module.navigation.NMS.Companion.instance"))
        val INSTANCE: NMS
            get() = instance
    }
}
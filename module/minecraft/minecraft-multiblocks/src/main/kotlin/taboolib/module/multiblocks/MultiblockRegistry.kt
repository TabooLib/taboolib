package taboolib.module.multiblocks

import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.common.runtime.PluginContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 多方块结构全局注册表（共享运行时按 {@link PluginContext} 隔离，并在卸载时自动清理）
 *
 * 管理当前插件作用域内已注册的多方块结构定义。
 *
 * @author FxRayHughes
 * @since 2026/3/30
 */
object MultiblockRegistry {

    private val REGISTRY_KEY = ContextKey.of<ConcurrentHashMap<String, IMultiblock>>("MultiblockRegistry.multiblocks")

    private fun mapFor(ctx: PluginContext): ConcurrentHashMap<String, IMultiblock> {
        return ctx.getOrPut(REGISTRY_KEY) {
            ConcurrentHashMap<String, IMultiblock>().also { map ->
                ctx.registerCloseableOnce(REGISTRY_KEY) { map.clear() }
            }
        }
    }

    private fun currentMap(): ConcurrentHashMap<String, IMultiblock> {
        return mapFor(TabooLib.activeContext())
    }

    /**
     * 注册一个多方块结构
     *
     * @param id 结构唯一标识符
     * @param multiblock 多方块结构实例
     */
    fun register(id: String, multiblock: IMultiblock) {
        multiblock.id = id
        currentMap()[id] = multiblock
    }

    /**
     * 获取已注册的多方块结构
     *
     * @param id 结构标识符
     * @return 多方块结构实例，未注册时返回 null
     */
    fun get(id: String): IMultiblock? {
        return currentMap()[id]
    }

    /**
     * 移除已注册的多方块结构
     *
     * @param id 结构标识符
     * @return 被移除的多方块结构实例，未注册时返回 null
     */
    fun unregister(id: String): IMultiblock? {
        return currentMap().remove(id)
    }

    /**
     * 获取所有已注册的多方块结构
     */
    fun getAll(): Map<String, IMultiblock> {
        return currentMap().toMap()
    }

    /**
     * 清空注册表
     */
    fun clear() {
        currentMap().clear()
    }
}

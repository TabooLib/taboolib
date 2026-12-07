package taboolib.module.ui

import org.bukkit.inventory.Inventory
import taboolib.common.TabooLib
import taboolib.common.runtime.ContextKey
import taboolib.common.util.t
import taboolib.module.ui.type.*
import taboolib.module.ui.type.impl.*
import java.util.concurrent.ConcurrentHashMap

interface Menu {

    /** 标题 */
    var title: String

    /** 构建菜单 */
    fun build(): Inventory

    companion object {

        private val impl = ConcurrentHashMap<Class<*>, Class<*>>()
        private val PLUGIN_IMPL_KEY = ContextKey.of<ConcurrentHashMap<Class<*>, Class<*>>>("Menu.impl")

        init {
            impl[Anvil::class.java] = AnvilImpl::class.java
            impl[Chest::class.java] = ChestImpl::class.java
            impl[Hopper::class.java] = HopperImpl::class.java
            impl[PageableChest::class.java] = PageableChestImpl::class.java
            impl[StorableChest::class.java] = StorableChestImpl::class.java
        }

        /** 注册实现 */
        fun registerImplementation(clazz: Class<*>, implementation: Class<*>) {
            val ctx = TabooLib.activeContextOrNull()
            if (ctx != null && !ctx.isClosed) {
                ctx.getOrPut(PLUGIN_IMPL_KEY) { ConcurrentHashMap() }[clazz] = implementation
            } else {
                impl[clazz] = implementation
            }
        }

        /** 获取实现 */
        fun getImplementation(clazz: Class<*>): Class<*> {
            val resolved = TabooLib.activeContextOrNull()?.get(PLUGIN_IMPL_KEY)?.get(clazz)
                ?: TabooLib.contextOfOrNull(clazz)?.get(PLUGIN_IMPL_KEY)?.get(clazz)
                ?: impl[clazz]
            return resolved ?: error(
                """
                    未能找到 ${clazz.name} 的实现。
                    Cannot find implementation for ${clazz.name}
                """.t()
            )
        }
    }
}
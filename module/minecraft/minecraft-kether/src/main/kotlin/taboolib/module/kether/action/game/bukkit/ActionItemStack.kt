@file:Suppress("DEPRECATION", "SpellCheckingInspection")

package taboolib.module.kether.action.game.bukkit

import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ItemMeta
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.util.asList
import taboolib.common5.Coerce
import taboolib.module.kether.*

@PlatformSide(Platform.BUKKIT)
object ActionItemStack {

    @KetherParser(["itemstack"])
    fun actionItemStack() = scriptParser {
        val str = it.nextParsedAction()
        actionTake { run(str).str { s -> ItemStack(Material.getMaterial(s.uppercase()) ?: error("Unknown material: $s")) } }
    }

    @KetherParser(["material"])
    fun actionMaterial() = scriptParser {
        val str = it.nextParsedAction()
        actionTake { run(str).str { s -> Material.getMaterial(s.uppercase()) ?: error("Unknown material: $s") } }
    }

    @KetherProperty(bind = ItemStack::class)
    fun propertyItemStack() = object : ScriptProperty<ItemStack>("item.operator") {

        override fun read(instance: ItemStack, key: String): Any? {
            return when (key) {
                "type", "material" -> instance.type
                "meta", "itemmeta" -> instance.itemMeta
                "data", "damage", "durability" -> instance.durability
                "name" -> instance.itemMeta?.displayName
                "lore" -> instance.itemMeta?.lore ?: arrayListOf<String>()
                else -> UNSUPPORTED
            }
        }

        override fun write(instance: ItemStack, key: String, value: Any?): Boolean {
            return when (key) {
                "type", "material" -> {
                    instance.type = (value as? Material) ?: Material.getMaterial(value.toString().uppercase()) ?: error("Unknown material: $value")
                    true
                }
                "meta", "itemmeta" -> {
                    instance.itemMeta = value as ItemMeta
                    true
                }
                "data", "damage", "durability" -> {
                    instance.durability = Coerce.toShort(value)
                    true
                }
                "name" -> {
                    val meta = instance.itemMeta
                    meta?.setDisplayName(value.toString())
                    instance.itemMeta = meta
                    true
                }
                "lore" -> {
                    val meta = instance.itemMeta
                    meta?.lore = value?.asList() ?: emptyList()
                    instance.itemMeta = meta
                    true
                }
                else -> false
            }
        }
    }

    @KetherProperty(bind = ItemMeta::class)
    fun propertyItemMeta() = object : ScriptProperty<ItemMeta>("itemMeta.operator") {

        override fun read(instance: ItemMeta, key: String): Any? {
            return when (key) {
                "name" -> instance.displayName
                "lore" -> instance.lore ?: arrayListOf<String>()
                else -> UNSUPPORTED
            }
        }

        override fun write(instance: ItemMeta, key: String, value: Any?): Boolean {
            return when (key) {
                "name" -> {
                    instance.setDisplayName(value.toString())
                    true
                }
                "lore" -> {
                    instance.lore = value?.asList() ?: emptyList()
                    true
                }
                else -> false
            }
        }
    }
}
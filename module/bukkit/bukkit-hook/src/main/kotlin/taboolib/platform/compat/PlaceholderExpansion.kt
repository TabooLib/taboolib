package taboolib.platform.compat

import me.clip.placeholderapi.PlaceholderAPI
import me.clip.placeholderapi.events.ExpansionUnregisterEvent
import org.bukkit.OfflinePlayer
import org.bukkit.entity.Player
import org.tabooproject.reflex.ReflexClass
import taboolib.common.LifeCycle
import taboolib.common.TabooLib
import taboolib.common.inject.ClassVisitor
import taboolib.common.platform.Awake
import taboolib.common.platform.function.registerBukkitListener
import taboolib.common.platform.function.submit
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.unsafeLazy
import taboolib.platform.BukkitPlatform

fun String.replacePlaceholder(): String {
    return try {
        PlaceholderAPI.setPlaceholders(null, this)
    } catch (ex: NoClassDefFoundError) {
        this
    }
}

fun List<String>.replacePlaceholder(): List<String> {
    return try {
        PlaceholderAPI.setPlaceholders(null, this)
    } catch (ex: NoClassDefFoundError) {
        this
    }
}

fun String.replacePlaceholder(player: Player): String {
    return try {
        PlaceholderAPI.setPlaceholders(player, this)
    } catch (ex: NoClassDefFoundError) {
        this
    }
}

fun List<String>.replacePlaceholder(player: Player): List<String> {
    return try {
        PlaceholderAPI.setPlaceholders(player, this)
    } catch (ex: NoClassDefFoundError) {
        this
    }
}

fun String.replacePlaceholder(player: OfflinePlayer): String {
    return try {
        PlaceholderAPI.setPlaceholders(player, this)
    } catch (ex: NoClassDefFoundError) {
        this
    }
}

fun List<String>.replacePlaceholder(player: OfflinePlayer): List<String> {
    return try {
        PlaceholderAPI.setPlaceholders(player, this)
    } catch (ex: NoClassDefFoundError) {
        this
    }
}

/**
 * TabooLib
 * taboolib.platform.compat.PlaceholderExpansion
 *
 * @author sky
 * @since 2021/7/20 1:53 下午
 */
interface PlaceholderExpansion {

    val identifier: String

    /**
     * 是否启用
     */
    val enabled: Boolean
        get() = true

    val autoReload: Boolean
        get() = false

    fun onPlaceholderRequest(player: Player?, args: String): String {
        return "onPlaceholderRequest(player: Player?, args: String) not implemented"
    }

    fun onPlaceholderRequest(player: OfflinePlayer?, args: String): String {
        if (player?.isOnline == true) {
            return onPlaceholderRequest(player.player, args)
        }
        return "onPlaceholderRequest(player: OfflinePlayer?, args: String) not implemented"
    }

    @Awake
    class PlaceholderRegister : ClassVisitor(0) {

        override fun targetSuperTypes(): Set<String> = setOf(PlaceholderExpansion::class.java.name)

        val hooked by unsafeLazy {
            runCatching { Class.forName("me.clip.placeholderapi.expansion.PlaceholderExpansion") }.isSuccess
        }

        override fun visitStart(clazz: ReflexClass) {
            if (hooked && clazz.structure.interfaces.any { it.name == PlaceholderExpansion::class.java.name }) {
                val expansion = findInstance(clazz) as? PlaceholderExpansion ?: error("PlaceholderExpansion must have an instance")
                if (!expansion.enabled) {
                    return
                }
                val ownerCtx = TabooLib.activeContext()
                val nativePlugin = BukkitPlatform.getNativePlugin(ownerCtx)
                val authorStr = nativePlugin.description.authors.toString()
                val versionStr = nativePlugin.description.version
                object : me.clip.placeholderapi.expansion.PlaceholderExpansion() {

                    override fun persist(): Boolean {
                        return true
                    }

                    override fun getIdentifier(): String {
                        return expansion.identifier
                    }

                    override fun getAuthor(): String {
                        return authorStr
                    }

                    override fun getVersion(): String {
                        return versionStr
                    }

                    override fun onPlaceholderRequest(player: Player?, params: String): String {
                        if (ownerCtx.isClosed) return ""
                        return ScopedContext.callWith(ownerCtx) { expansion.onPlaceholderRequest(player, params) }
                    }

                    override fun onRequest(player: OfflinePlayer?, params: String): String {
                        if (ownerCtx.isClosed) return ""
                        return ScopedContext.callWith(ownerCtx) { expansion.onPlaceholderRequest(player, params) }
                    }
                }.also { papiExpansion ->
                    ownerCtx.registerCloseable(AutoCloseable {
                        runCatching { papiExpansion.unregister() }
                    })
                    // 自动重载
                    if (expansion.autoReload) {
                        registerBukkitListener(ExpansionUnregisterEvent::class.java, func = {
                            if (it.expansion == papiExpansion && !ownerCtx.isClosed) {
                                submit(executor = {
                                    if (!ownerCtx.isClosed) {
                                        papiExpansion.register()
                                    }
                                }, ctx = ownerCtx)
                            }
                        }, ctx = ownerCtx)
                    }
                }.register()
            }
        }

        override fun getLifeCycle(): LifeCycle {
            return LifeCycle.ENABLE
        }
    }
}

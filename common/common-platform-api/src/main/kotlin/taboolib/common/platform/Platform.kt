package taboolib.common.platform

/**
 * TabooLib
 * taboolib.common.platform.Platform
 *
 * @author sky
 * @since 2021/6/16 1:41 上午
 */
enum class Platform(
    private val key: String,
    private val checkClass: String?,
) {

    BUKKIT("Bukkit", "org.bukkit.Bukkit"),

    BUNGEE("Bungee", "net.md_5.bungee.BungeeCord"),

    VELOCITY("Velocity", "com.velocitypowered.api.plugin.Plugin"),

    AFYBROKER("AfyBroker", "net.afyer.afybroker.server.Broker"),

    APPLICATION("Application", null);

    fun key(): String {
        return key
    }

    fun checkClass(): String? {
        return checkClass
    }

    companion object {

        /** 当前运行平台。 */
        @JvmField
        val CURRENT: Platform = current()

        /** 获取属于 Minecraft 的平台类型。 */
        @JvmStatic
        fun minecraft(): Array<Platform> {
            return arrayOf(BUKKIT, BUNGEE, VELOCITY, AFYBROKER)
        }

        /** 获取当前运行平台。 */
        private fun current(): Platform {
            for (platform in minecraft()) {
                val cls = platform.checkClass() ?: continue
                try {
                    Class.forName(cls, false, Platform::class.java.classLoader)
                    return platform
                } catch (_: ClassNotFoundException) {
                }
            }
            return APPLICATION
        }
    }
}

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

    // 使用服务端实现类检测, 避免其他插件 shade 的 API 类 (如 Snap 内嵌的 Bungee API) 造成误判
    VELOCITY("Velocity", "com.velocitypowered.proxy.VelocityServer"),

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
            return arrayOf(BUKKIT, VELOCITY, BUNGEE, AFYBROKER)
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

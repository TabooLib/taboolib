package taboolib.module.nms.remap

import org.tabooproject.reflex.ReflexRemapper
import taboolib.common.io.isDevelopmentMode
import taboolib.common.io.newFile
import taboolib.common.platform.function.getDataFolder
import taboolib.common.util.unsafeLazy
import taboolib.module.nms.MinecraftVersion
import java.util.concurrent.ConcurrentHashMap

/**
 * TabooLib
 * taboolib.module.nms.remap.RemapReflex
 *
 * @author 坏黑
 * @since 2024/7/21 17:56
 */
abstract class RemapReflex : ReflexRemapper {

    // 环境信息
    val isUniversal = MinecraftVersion.isUniversal
    val major = MinecraftVersion.major

    // 缓存信息（共享内核进程内单例缓存）
    val fieldRemapCacheMap = sharedFieldRemapCache
    val methodRemapCacheMap = sharedMethodRemapCache

    // 映射信息（惰性初始化，避免插件 LOAD 阶段无条件解析整套 Spigot/Paper 映射表）
    val spigotMapping by unsafeLazy { MinecraftVersion.spigotMapping }
    val paperMapping by unsafeLazy { MinecraftVersion.paperMapping }

    fun saveField(namespace: String, old: String, new: String) {
        fieldRemapCacheMap[namespace] = new
        // 开发者模式下保存映射信息
        if (isDevelopmentMode) {
            runCatching { newFile(getDataFolder(), ".dev/remap.txt").appendText("f\t$namespace\t$old\t$new\n") }
        }
    }

    fun saveMethod(namespace: String, old: String, new: String, descriptor: String?) {
        methodRemapCacheMap[namespace] = new
        // 开发者模式下保存映射信息
        if (isDevelopmentMode) {
            runCatching { newFile(getDataFolder(), ".dev/remap.txt").appendText("m\t$namespace\t$old\t$new\t$descriptor\n") }
        }
    }

    /**
     * 这里存在一个潜在问题，与 NMSProxy 不同的是无法确认它来自何种对照表
     * 因此要从两边猜
     */
    fun matchName(name: String): Pair<String?, String?> {
        val className = name.replace('/', '.')
        var spigotName = paperMapping.classMapMojangToSpigot[className]
        val mojangName: String?
        // 不为空说明 name 是 Mojang 名
        if (spigotName != null) {
            mojangName = className
        } else {
            spigotName = className
            mojangName = paperMapping.classMapSpigotToMojang[className]
        }
        return spigotName to mojangName
    }

    fun translate(key: String): String {
        return MinecraftVersion.paperMapping.classMapSpigotToMojang[key.replace('/', '.')] ?: key
    }

    companion object {

        private val sharedFieldRemapCache = ConcurrentHashMap<String, String>()
        private val sharedMethodRemapCache = ConcurrentHashMap<String, String>()

        /**
         * 1.17+ 仅混淆 `net.minecraft.*`（及极少数 `com.mojang.*`）类，非 NMS 类直接快返，
         * 避免对 `PluginCommand`、`CraftServer` 等普通类使用 Reflex 时提前触发整套 Paper/Spigot 映射解析。
         */
        internal fun isRemappableClass(name: String): Boolean {
            return name.startsWith("net.minecraft.")
                || name.startsWith("net/minecraft/")
                || name.startsWith("com.mojang.")
                || name.startsWith("com/mojang/")
        }
    }
}
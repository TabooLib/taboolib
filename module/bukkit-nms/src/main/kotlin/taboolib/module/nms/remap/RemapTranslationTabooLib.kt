package taboolib.module.nms.remap

import taboolib.module.nms.MinecraftVersion
import taboolib.module.nms.remap.RemapHelper.checkParameterType

/**
 * TabooLib 内部类转译器
 *
 * TabooLib
 * taboolib.module.nms.remap.RemapTranslationTabooLib
 *
 * 只有 Paper 1.20.6+ 才会启用该类用于转译 TabooLib 类。
 * 与 RemapTranslation 不同的是，此实现不会进行父类检索。
 *
 * @author 坏黑
 * @since 2024/7/21 04:13
 */
class RemapTranslationTabooLib : RemapTranslation() {

    val descriptorCache = HashMap<String, String>()

    override fun mapFieldName(owner: String, name: String, descriptor: String): String {
        val ownerName = resolveSpigotName(owner) ?: owner.replace('/', '.')
        val obf = MinecraftVersion.spigotMapping.findFieldMojang(ownerName, name, matchMojangToo = true) ?: return name
        val mojangName = translate(owner).replace('/', '.')
        return MinecraftVersion.paperMapping.findFieldTranslate(mojangName, obf) ?: name
    }

    override fun mapMethodName(owner: String, name: String, descriptor: String): String {
        val ownerName = resolveSpigotName(owner) ?: owner.replace('/', '.')
        val obf = MinecraftVersion.spigotMapping.findMethodByName(ownerName, name, matchMojangToo = true) { md ->
            parametersMatch(descriptor, md)
        }?.mojangName ?: return name
        val mojangName = translate(owner).replace('/', '.')
        return MinecraftVersion.paperMapping.findMethodByMojang(mojangName, obf) { md ->
            parametersMatch(descriptor, md)
        }?.translateName ?: name
    }

    /**
     * 包名转换方法
     */
    override fun translate(key: String): String {
        // obc
        if (key.startsWith("org/bukkit/craftbukkit")) {
            return key.replace(obc1, obc3)
        }
        // 将低版本包名替换为高版本包名
        // net/minecraft/server/v1_17_R1/EntityPlayer -> net/minecraft/server/level/EntityPlayer
        val paperMapping = MinecraftVersion.paperMapping
        val exactName = paperMapping.classMapSpigotToMojang[key.replace('/', '.')]
        if (exactName != null) {
            return exactName.replace('.', '/')
        }
        if (!key.startsWith("net/minecraft/")) {
            return key
        }
        // Spigot 会在版本间移动类的包路径，按当前映射中的类名重新定位后再转为 Mojang 路径。
        // 先转为 Spigot.FullName
        var spigotName = resolveSpigotName(key) ?: return key
        // 在转为 Mojang.FullName
        spigotName = paperMapping.classMapSpigotToMojang[spigotName] ?: spigotName
        return spigotName.replace('.', '/')
    }

    /**
     * 将历史 Spigot 类路径解析为当前版本的 Spigot 完整类名。
     */
    private fun resolveSpigotName(key: String): String? {
        val className = key.replace('/', '.')
        val paperMapping = MinecraftVersion.paperMapping
        if (className in paperMapping.classMapSpigotToMojang) {
            return className
        }
        val spigotName = paperMapping.classMapMojangToSpigot[className]
        if (spigotName != null) {
            return spigotName
        }
        val simpleName = key.substringAfterLast('/')
        return paperMapping.classMapSpigotS2F[simpleName]
    }

    /**
     * 比较方法参数，无法加载的历史版本类型视为当前候选不匹配。
     */
    private fun parametersMatch(descriptor: String, mappingDescriptor: String): Boolean {
        return try {
            checkParameterType(descriptor, mappingDescriptor)
        } catch (_: Throwable) {
            false
        }
    }
}

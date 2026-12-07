package taboolib.module.nms.test

import org.bukkit.Bukkit
import taboolib.common.BinaryCache
import taboolib.common.Test
import taboolib.common.platform.function.info
import taboolib.module.nms.MinecraftVersion
import taboolib.module.nms.NMSSign
import taboolib.module.nms.inputSign
import taboolib.module.nms.nmsProxy
import java.lang.reflect.Constructor

/**
 * TabooLib
 * taboolib.test.nms_util.TestNMSSign
 *
 * @author 坏黑
 * @since 2024/9/8 00:56
 */
object TestNMSSign : Test() {

    override fun check(): List<Result> {
        val player = Bukkit.getOnlinePlayers().firstOrNull()
        val results = arrayListOf<Result>()
        results += sandbox("NMSSign:blockPositionRemap") {
            if (MinecraftVersion.isUniversalCraftBukkit && !MinecraftVersion.isUnobfuscated) {
                val mapping = MinecraftVersion.paperMapping
                check(mapping.classMapSpigotToMojang["net.minecraft.core.BlockPosition"] == "net.minecraft.core.BlockPos")
                check(mapping.classMapSpigotS2F["BlockPosition"] == "net.minecraft.core.BlockPosition")

                val implementation = nmsProxy<NMSSign>()
                check(implementation.javaClass.simpleName == "NMSSignImpl")
                val constructor = implementation.javaClass.getMethod("getConstructorPacketOutSignEditor").invoke(implementation) as Constructor<*>
                check(constructor.parameterTypes.contentEquals(arrayOf(Class.forName("net.minecraft.core.BlockPos"), java.lang.Boolean.TYPE)))

                val remapDirectory = BinaryCache.getCacheFile().resolve("binary/remap")
                val generatedClasses = remapDirectory.listFiles()
                    ?.filter { it.name.startsWith("taboolib.module.nms.NMSSignImpl") }
                    ?: emptyList()
                check(generatedClasses.isNotEmpty())
                val staleReference = generatedClasses.firstOrNull { file ->
                    val bytecode = file.readBytes().toString(Charsets.ISO_8859_1)
                    bytecode.contains("net/minecraft/server/v1_12_R1/BlockPosition") ||
                        bytecode.contains("net/minecraft/server/v1_16_R1/BlockPosition")
                }
                check(staleReference == null) {
                    "生成的 NMSSignImpl 字节码仍包含旧 BlockPosition 引用: ${staleReference?.name}"
                }
            }
        }
        if (player != null) {
            results += listOf(
                sandbox("NMSSign:implementation") {
                    val expected = if (MinecraftVersion.isUnobfuscated) "NMSSignImpl26" else "NMSSignImpl"
                    check(NMSSign.instance.javaClass.simpleName == expected)
                },
                sandbox("NMSSign:inputSign()") {
                    player.inputSign(arrayOf("E2E")) {
                        info("输入 ${it.contentToString()}")
                        if (it.firstOrNull() == "E2E") {
                            info("[E2E-PROBE] SIGN_CALLBACK")
                        }
                    }
                },
            )
        }
        return results
    }
}

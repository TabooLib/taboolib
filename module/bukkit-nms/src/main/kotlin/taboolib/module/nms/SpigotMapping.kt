package taboolib.module.nms

import com.google.gson.JsonParser
import taboolib.common.env.RuntimeEnv
import taboolib.common.util.unsafeLazy

class SpigotMapping(val combined: String, val fields: String) {

    companion object {

        /**
         * 当前运行环境所对应的 Spigot Mapping 文件
         */
        val current: SpigotMapping? by unsafeLazy {
            // 获取当前运行版本
            val version = if (MinecraftVersion.isUniversal) MinecraftVersion.runningVersion else "1.17"
            // 解析文件
            JsonParser().parse(Mapping.mappingJson!!.decodeToString()).asJsonArray.forEach {
                val obj = it.asJsonObject
                if (version == obj["version"].asString) {
                    // 解析 Json
                    val combined = obj["combined"].asJsonObject
                    val combinedHash = combined["hash"].asString
                    val fields = obj["fields"].asJsonObject
                    val fieldsHash = fields["hash"].asString
                    // 下载资源文件
                    RuntimeEnv.ENV_ASSETS.loadAssets("", combinedHash, "${Mapping.OSS_URL}${combined["file"].asString}", true)
                    RuntimeEnv.ENV_ASSETS.loadAssets("", fieldsHash, "${Mapping.OSS_URL}${fields["file"].asString}", true)
                    return@unsafeLazy SpigotMapping(combinedHash, fieldsHash)
                }
            }
            null
        }
    }
}

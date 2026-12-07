package taboolib.module.nms

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * 验证 Mapping 按类名 O(1) 索引查询、列表变更后索引自动刷新、以及 Spigot 短类名索引去歧义保护。
 */
class MappingSharedTest {

    @Test
    fun testIndexedLookupAndDynamicRefresh() {
        val mapping = Mapping()
        mapping.fields += Mapping.Field("net.minecraft.SystemUtils", "a", "NIL_UUID")
        mapping.fields += Mapping.Field("net.minecraft.world.entity.Entity", "b", "id")
        mapping.methods += Mapping.Method("net.minecraft.SystemUtils", "c", "getEpochMillis", "()J")

        assertEquals("a", mapping.findFieldMojang("net.minecraft.SystemUtils", "NIL_UUID"))
        assertEquals("a", mapping.findFieldMojang("net.minecraft.SystemUtils", "a", matchMojangToo = true))
        assertEquals("NIL_UUID", mapping.findFieldTranslate("net.minecraft.SystemUtils", "a"))
        assertEquals("c", mapping.findMethodByName("net.minecraft.SystemUtils", "getEpochMillis") { it == "()J" }?.mojangName)
        assertEquals("getEpochMillis", mapping.findMethodByMojang("net.minecraft.SystemUtils", "c") { it == "()J" }?.translateName)
        assertNull(mapping.findFieldMojang("net.minecraft.NotExist", "x"))

        // 列表动态新增后索引自动重建，新条目可立即被查到
        mapping.fields += Mapping.Field("net.minecraft.Custom", "x", "customField")
        mapping.methods += Mapping.Method("net.minecraft.Custom", "m", "customMethod", "()V")
        assertEquals("x", mapping.findFieldMojang("net.minecraft.Custom", "customField"))
        assertEquals("customMethod", mapping.findMethodByMojang("net.minecraft.Custom", "m") { it == "()V" }?.translateName)
    }

    @Test
    fun testRebuildSpigotSimpleNamesSkipsAmbiguousNames() {
        val mapping = Mapping()
        mapping.classMapSpigotToMojang["net.minecraft.core.BlockPosition"] = "net.minecraft.core.BlockPos"
        mapping.classMapSpigotToMojang["net.minecraft.world.level.Duplicate"] = "net.minecraft.a.Duplicate"
        mapping.classMapSpigotToMojang["net.minecraft.server.level.Duplicate"] = "net.minecraft.b.Duplicate"

        mapping.rebuildSpigotSimpleNames()

        assertEquals("net.minecraft.core.BlockPosition", mapping.classMapSpigotS2F["BlockPosition"])
        assertNull(mapping.classMapSpigotS2F["Duplicate"], "不同包下同名类不应写入短名索引")
    }
}

package taboolib.module.nms

import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * 纯 JVM 验证 bukkit-nms-tag 的全部核心模型：
 * ItemTag / ItemTagData / ItemTagList / ItemTagSerializer / ItemTagReader / 深层路径操作 / 深拷贝独立性。
 */
class ItemTagUnitTest {

    private class MockPaperServer(delegate: Server) : Server by delegate

    private class PureJvmNMSItemTag : NMSItemTag() {
        override fun newItemTag(): ItemTag = ItemTag()
        override fun getNMSCopy(itemStack: ItemStack): Any = error("unused")
        override fun getBukkitCopy(itemStack: Any): ItemStack = error("unused")
        override fun getItemTag(itemStack: ItemStack, onlyCustom: Boolean): ItemTag = ItemTag()
        override fun setItemTag(itemStack: ItemStack, itemTag: ItemTag, onlyCustom: Boolean): ItemStack = itemStack
        override fun itemTagToString(itemTagData: ItemTagData): String = ItemTagSerializer.serializeData(itemTagData).toString()
        override fun itemTagToNMSCopy(itemTagData: ItemTagData): Any = error("unused")
        override fun itemTagToBukkitCopy(nbtTag: Any): ItemTagData = error("unused")
        override fun setItemCanBreak(itemStack: ItemStack, blocks: List<String>): ItemStack = itemStack
        override fun setItemCanPlaceOn(itemStack: ItemStack, blocks: List<String>): ItemStack = itemStack
        override fun hasItemCanBreak(itemStack: ItemStack): Boolean = false
        override fun hasItemCanPlaceOn(itemStack: ItemStack): Boolean = false
        override fun removeItemCanBreak(itemStack: ItemStack): ItemStack = itemStack
        override fun removeItemCanPlaceOn(itemStack: ItemStack): ItemStack = itemStack
        override fun toMinecraftJson(itemStack: ItemStack): String = "{}"
        override fun fromMinecraftJson(json: String): ItemStack? = null
    }

    companion object {
        @JvmStatic
        @BeforeAll
        fun installMockServer() {
            val server = Proxy.newProxyInstance(ItemTagUnitTest::class.java.classLoader, arrayOf(Server::class.java)) { _, m, _ ->
                when (m.name) {
                    "getLogger" -> Logger.getLogger("ItemTagUnitTest")
                    "getName" -> "Paper"
                    "getVersion" -> "git-Paper-133 (MC: 1.21.1)"
                    "getBukkitVersion" -> "1.21.1-R0.1-SNAPSHOT"
                    else -> null
                }
            } as Server
            val serverField = Bukkit::class.java.getDeclaredField("server")
            serverField.isAccessible = true
            serverField.set(null, MockPaperServer(server))

            // 注册纯 JVM NMSItemTag 桩以测试与服务端无关的 ItemTag / ItemTagSerializer / ItemTagReader 逻辑
            val instanceMapField = Class.forName("taboolib.module.nms.MinecraftServerUtilKt").getDeclaredField("nmsProxyInstanceMap")
            instanceMapField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val map = instanceMapField.get(null) as ConcurrentHashMap<String, Any>
            map["${NMSItemTag::class.java.name}:{name}Impl:"] = PureJvmNMSItemTag()
        }
    }

    @Test
    fun testAllPrimitiveAndArrayTypesRoundTripViaSerializer() {
        val tag = ItemTag()
        tag["b"] = ItemTagData(12.toByte())
        tag["s"] = ItemTagData((-345).toShort())
        tag["i"] = ItemTagData(987654)
        tag["l"] = ItemTagData(9_000_000_000L)
        tag["f"] = ItemTagData(3.25f)
        tag["d"] = ItemTagData(-123.456)
        tag["str"] = ItemTagData("hello, world! [1,2]")
        tag["ba"] = ItemTagData(byteArrayOf(-128, 0, 127))
        tag["ia"] = ItemTagData(intArrayOf(Int.MIN_VALUE, 0, Int.MAX_VALUE))
        tag["la"] = ItemTagData(longArrayOf(Long.MIN_VALUE, 42L, Long.MAX_VALUE))

        val nested = ItemTag()
        nested["flag"] = ItemTagData(1.toByte())
        tag["nested"] = nested

        val list = ItemTagList.of(ItemTagData("alpha"), ItemTagData(7), nested.clone())
        tag["list"] = list

        val jsonObj = ItemTagSerializer.serializeTag(tag)
        val restored = ItemTagSerializer.deserializeTag(jsonObj)

        assertEquals(12.toByte(), restored["b"]?.asByte())
        assertEquals((-345).toShort(), restored["s"]?.asShort())
        assertEquals(987654, restored["i"]?.asInt())
        assertEquals(9_000_000_000L, restored["l"]?.asLong())
        assertEquals(3.25f, restored["f"]?.asFloat())
        assertEquals(-123.456, restored["d"]?.asDouble())
        assertEquals("hello, world! [1,2]", restored["str"]?.asString())
        assertArrayEquals(byteArrayOf(-128, 0, 127), restored["ba"]?.asByteArray())
        assertArrayEquals(intArrayOf(Int.MIN_VALUE, 0, Int.MAX_VALUE), restored["ia"]?.asIntArray())
        assertArrayEquals(longArrayOf(Long.MIN_VALUE, 42L, Long.MAX_VALUE), restored["la"]?.asLongArray())
        assertEquals(1.toByte(), restored["nested"]?.asCompound()?.get("flag")?.asByte())
        val restoredList = restored["list"]?.asList()!!
        assertEquals(3, restoredList.size)
        assertEquals("alpha", restoredList[0].asString())
        assertEquals(7, restoredList[1].asInt())
        assertEquals(1.toByte(), restoredList[2].asCompound()["flag"]?.asByte())

        // ItemTag.toJson / fromJson 往返一致
        val viaString = ItemTag.fromJson(tag.toJson())
        assertEquals(tag.keys, viaString.keys)
        assertEquals("hello, world! [1,2]", viaString["str"]?.asString())
    }

    @Test
    fun testDeepPathsAndCloneIndependence() {
        val original = ItemTag()
        assertNull(original.putDeep("a.b.c", 10))
        assertEquals(10, original.getDeep("a.b.c")?.asInt())
        assertEquals(10, original.putDeep("a.b.c", 20)?.asInt())
        assertEquals(20, original.getDeep("a.b.c")?.asInt())

        original["arr"] = ItemTagData(byteArrayOf(1, 2, 3))
        original["items"] = ItemTagList.of(ItemTagData("x"), ItemTagData("y"))

        val cloned = original.clone().asCompound()
        cloned.putDeep("a.b.c", 99)
        cloned["arr"]!!.asByteArray()[0] = 9
        cloned["items"]!!.asList()[0] = ItemTagData("z")

        assertEquals(20, original.getDeep("a.b.c")?.asInt())
        assertArrayEquals(byteArrayOf(1, 2, 3), original["arr"]!!.asByteArray())
        assertEquals("x", original["items"]!!.asList()[0].asString())

        assertEquals(20, original.removeDeep("a.b.c")?.asInt())
        assertNull(original.getDeep("a.b.c"))
    }

    @Test
    fun testItemTagReaderTypedAccessAndJsonPersistence() {
        val id = UUID.fromString("12345678-1234-5678-9abc-def012345678")
        val reader = ItemTagReader(ItemTag())
        reader["meta.owner"] = "Steve"
        reader["meta.level"] = 5
        reader["meta.ratio"] = 0.75
        reader["meta.active"] = true
        reader["meta.uuid"] = id
        reader["meta.tags"] = listOf("a", "b")
        reader["meta.scores"] = listOf(1.5, 2.5)

        assertEquals("Steve", reader.getString("meta.owner"))
        assertEquals("fallback", reader.getString("meta.missing", "fallback"))
        assertEquals(5, reader.getInt("meta.level"))
        assertEquals(0.75, reader.getDouble("meta.ratio"))
        assertTrue(reader.getBoolean("meta.active"))
        assertEquals(id, reader.getUUID("meta.uuid"))
        assertEquals(listOf("a", "b"), reader.getStringList("meta.tags"))
        assertEquals(listOf(1.5, 2.5), reader.getDoubleList("meta.scores"))
        assertTrue(reader.getKeys("meta").containsAll(setOf("owner", "level", "ratio", "active", "uuid", "tags", "scores")))

        val restored = ItemTagReader(ItemTag())
        restored.loadFormJson(reader.toJson())
        assertEquals("Steve", restored.getString("meta.owner"))
        assertEquals(id, restored.getUUID("meta.uuid"))
        restored.remove("meta.owner")
        assertNull(restored.getString("meta.owner"))
    }

    @Test
    fun testItemTagListUsesArrayListBacking() {
        val list = ItemTagList()
        val valueField = ItemTagList::class.java.getDeclaredField("value")
        valueField.isAccessible = true
        val backing = valueField.get(list)
        assertTrue(backing is ArrayList<*>, "ItemTagList should be backed by ArrayList rather than CopyOnWriteArrayList, got ${backing?.javaClass?.name}")
    }
}

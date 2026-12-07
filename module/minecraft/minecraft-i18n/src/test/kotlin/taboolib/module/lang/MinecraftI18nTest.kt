package taboolib.module.lang

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.platform.ProxyPlayer
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type as ConfigType
import taboolib.module.lang.inline.TranslatedString
import taboolib.module.lang.inline.TranslatedStringList
import taboolib.module.lang.inline.getTranslatedString
import taboolib.module.lang.inline.getTranslatedStringList
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class MinecraftI18nTest {

    @TempDir
    lateinit var tempDir: Path

    private class FakePlayerRecord(
        val name: String,
        var locale: String,
    ) {
        val messages = mutableListOf<String>()
        val rawMessages = mutableListOf<String>()
        val titles = mutableListOf<String>()
        val actionBars = mutableListOf<String>()

        fun asProxy(): ProxyPlayer {
            val uuid = UUID.randomUUID()
            return Proxy.newProxyInstance(
                ProxyPlayer::class.java.classLoader,
                arrayOf(ProxyPlayer::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "getOrigin" -> this
                    "getName" -> name
                    "getUniqueId" -> uuid
                    "getLocale" -> locale
                    "isOnline" -> true
                    "isOp" -> false
                    "sendMessage" -> {
                        messages.add(args[0].toString())
                        null
                    }
                    "sendRawMessage" -> {
                        rawMessages.add(args[0].toString())
                        null
                    }
                    "sendTitle" -> {
                        titles.add("${args[0]}|${args[1]}")
                        null
                    }
                    "sendActionBar" -> {
                        actionBars.add(args[0].toString())
                        null
                    }
                    "toString" -> "FakePlayer($name,$locale)"
                    "hashCode" -> System.identityHashCode(this)
                    "equals" -> false
                    else -> null
                }
            } as ProxyPlayer
        }
    }

    private fun buildPluginJar(name: String, resources: Map<String, String>): File {
        val jarFile = tempDir.resolve("$name.jar").toFile()
        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            resources.forEach { (entryPath, content) ->
                jos.putNextEntry(JarEntry(entryPath))
                jos.write(content.toByteArray(StandardCharsets.UTF_8))
                jos.closeEntry()
            }
        }
        return jarFile
    }

    private fun newPluginContext(pluginId: String, resources: Map<String, String>): PluginContext {
        val dataFolder = tempDir.resolve("data-$pluginId").toFile().apply { mkdirs() }
        val jarFile = buildPluginJar(pluginId, resources)
        val ctx = PluginContext(pluginId, "1.0.0", dataFolder, jarFile, javaClass.classLoader, Any())
        ScopedContext.runWith(ctx) {
            Language.releasePath = "${tempDir.resolve("released").toAbsolutePath().toString().replace('\\', '/')}/{0}/lang/{1}"
            Language.enableFileWatcher = false
            Language.reload(ctx)
        }
        return ctx
    }

    @Test
    fun testMultiLocaleLoadingPlaceholdersFallbackAndNodeTypes() {
        val zhYaml = """
            greeting: '&a你好, {0}! 你有 {1} 枚金币'
            only-default: '仅默认中文有此键: {0}'
            only-default-list:
              - '默认第一行 {0}'
              - '默认第二行'
            tips:
              - '&e提示1: {0}'
              - '&e提示2'
            simple-node:
              type: simple_text
              text: '[点击我](cmd=/help;c=green) {0}'
            json-node:
              type: json
              text:
                - '欢迎 [玩家{0}] 查看 [commands.drop.success.single]'
              args:
                - hover: '悬停提示 {0}'
                  command: '/say {0}'
                - type: 'translate:1:Stone'
            title-node:
              type: title
              title: '主标题 {0}'
              subtitle: '副标题 {1}'
            bar-node:
              type: actionbar
              text: '动作栏 {0}'
        """.trimIndent()

        val enYaml = """
            greeting: '&bHello, {0}! Coins: {1}'
            tips:
              - '&bTip1: {0}'
              - '&bTip2'
        """.trimIndent()

        val enShortYaml = """
            greeting: 'ShortEn {0}'
        """.trimIndent()

        val ctx = newPluginContext(
            "I18nBasic",
            mapOf(
                "lang/zh_CN.yml" to zhYaml,
                "lang/en_US.yml" to enYaml,
                "lang/en.yml" to enShortYaml,
            )
        )
        try {
            ScopedContext.runWith(ctx) {
                // Verify en and en_US did not collide on prefix
                assertEquals("ShortEn {0}", (Language.languageFile["en"]?.nodes?.get("greeting") as? TypeText)?.text)
                assertEquals("&bHello, {0}! Coins: {1}", (Language.languageFile["en_US"]?.nodes?.get("greeting") as? TypeText)?.text)

                val zhPlayerRec = FakePlayerRecord("ZhUser", "zh_CN")
                val zhPlayer = zhPlayerRec.asProxy()
                val enPlayerRec = FakePlayerRecord("EnUser", "en_GB") // transfers to en_US
                val enPlayer = enPlayerRec.asProxy()

                // Placeholder & multi-arg replacement + color transfer
                assertEquals("§a你好, Steve! 你有 42 枚金币", zhPlayer.asLangText("greeting", "Steve", 42))
                assertEquals("§bHello, Alex! Coins: 99", enPlayer.asLangText("greeting", "Alex", 99))

                // Missing key in en_US falls back to default language zh_CN
                assertEquals("仅默认中文有此键: X", enPlayer.asLangText("only-default", "X"))
                assertEquals(listOf("默认第一行 Y", "默认第二行"), enPlayer.asLangTextList("only-default-list", "Y"))

                // Truly missing key returns {node} / null
                assertEquals("{no-such-key}", enPlayer.asLangText("no-such-key"))
                assertNull(enPlayer.asLangTextOrNull("no-such-key"))

                // List node
                assertEquals(listOf("§bTip1: A", "§bTip2"), enPlayer.asLangTextList("tips", "A"))

                // TypeSimpleText, TypeJson (with translate:1:Stone regression!), TypeTitle, TypeActionBar
                zhPlayer.sendLang("simple-node", "OK")
                assertTrue(zhPlayerRec.rawMessages.last().contains("/help"))
                assertTrue(zhPlayerRec.rawMessages.last().contains("OK"))

                zhPlayer.sendLang("json-node", "Hero")
                val jsonRaw = zhPlayerRec.rawMessages.last()
                assertTrue(jsonRaw.contains("/say Hero"))
                assertTrue(jsonRaw.contains("commands.drop.success.single"))
                assertTrue(jsonRaw.contains("Stone"))

                zhPlayer.sendLang("title-node", "T1", "S1")
                assertEquals(listOf("主标题 T1|副标题 S1"), zhPlayerRec.titles)

                zhPlayer.sendLang("bar-node", "B1")
                assertEquals(listOf("动作栏 B1"), zhPlayerRec.actionBars)

                // Inline language with @lang: comment
                val cfg = Configuration.loadFromString(
                    """
                    item:
                      # @lang:greeting
                      name: '默认名'
                      # @lang:tips
                      lore:
                        - '默认Lore'
                    """.trimIndent(),
                    ConfigType.YAML
                )
                val inlineName = cfg.getTranslatedString("item.name")!!
                val inlineLore = cfg.getTranslatedStringList("item.lore")
                assertEquals("&bHello, {0}! Coins: {1}", inlineName.get("en_GB"))
                assertEquals(listOf("&bTip1: {0}", "&bTip2"), inlineLore.get("en_GB"))
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun testDualPluginContextIsolationAndDeferredTranslatedReads() {
        val ctxA = newPluginContext(
            "LangPluginA",
            mapOf(
                "lang/zh_CN.yml" to """
                    shared-key: '来自插件A: {0}'
                    shared-list:
                      - 'A-1'
                      - 'A-2'
                    alpha-default-only: 'A仅默认有'
                """.trimIndent(),
                "lang/en_US.yml" to """
                    shared-key: 'FromPluginA: {0}'
                """.trimIndent(),
            )
        )
        val ctxB = newPluginContext(
            "LangPluginB",
            mapOf(
                "lang/zh_CN.yml" to """
                    shared-key: '来自插件B: {0}'
                    shared-list:
                      - 'B-1'
                      - 'B-2'
                """.trimIndent(),
                "lang/en_US.yml" to """
                    shared-key: 'FromPluginB: {0}'
                """.trimIndent(),
            )
        )
        try {
            val player = FakePlayerRecord("DualTester", "zh_CN").asProxy()

            // Create TranslatedString & TranslatedStringList inside Plugin A
            lateinit var tsA: TranslatedString
            lateinit var tsFallbackA: TranslatedString
            lateinit var tslA: TranslatedStringList
            ScopedContext.runWith(ctxA) {
                assertEquals("来自插件A: 1", player.asLangText("shared-key", 1))
                tsA = TranslatedString("shared-key", "default-A")
                tsFallbackA = TranslatedString("alpha-default-only", "default-fallback")
                tslA = TranslatedStringList("shared-list", listOf("def-A"))
            }

            // Inside Plugin B: asLangText returns B, while A's TranslatedString/List STILL resolve to A!
            lateinit var tsB: TranslatedString
            ScopedContext.runWith(ctxB) {
                assertEquals("来自插件B: 2", player.asLangText("shared-key", 2))
                tsB = TranslatedString("shared-key", "default-B")

                // Cross-plugin read: A's handles must NOT bleed into B
                assertEquals("来自插件A: {0}", tsA.get("zh_CN"))
                assertEquals("FromPluginA: {0}", tsA.get("en_GB"))
                assertEquals("A仅默认有", tsFallbackA.get("en_US"))
                assertEquals(listOf("A-1", "A-2"), tslA.get("zh_CN"))
                assertEquals("来自插件B: {0}", tsB.get("zh_CN"))
            }

            // Off-stack read (no active ScopedContext): ownerCtx still resolves accurately
            assertNull(ScopedContext.currentOrNull())
            assertEquals("来自插件A: {0}", tsA.get("zh_CN"))
            assertEquals("来自插件B: {0}", tsB.get("zh_CN"))

            // Unload Plugin A: A's cache released & TranslatedString falls back to default, B stays intact
            ctxA.close()
            assertEquals("default-A", tsA.get("zh_CN"))
            assertEquals(listOf("def-A"), tslA.get("zh_CN"))
            // Reload on closed context must be a safe no-op
            assertDoesNotThrow { Language.reload(ctxA) }

            // Plugin B completely unaffected
            assertEquals("来自插件B: {0}", tsB.get("zh_CN"))
            ScopedContext.runWith(ctxB) {
                assertEquals("来自插件B: 3", player.asLangText("shared-key", 3))
            }
        } finally {
            ctxA.close()
            ctxB.close()
        }
    }

    class RecordingNode : Type {
        companion object {
            val values = mutableListOf<String>()
        }

        override fun init(source: Map<String, Any>) {
            values += source.getValue("text").toString()
        }

        override fun send(sender: taboolib.common.platform.ProxyCommandSender, vararg args: Any) = Unit
    }

    @Test
    fun testIdenticalLanguageFileBuildsNodesOnceAndSameSizeEditIsApplied() {
        val source = "message: {type: text, text: old}"
        val ctx = newPluginContext("SingleParse", mapOf("lang/en.yml" to source))
        try {
            ScopedContext.runWith(ctx) {
                Language.languageType["text"] = RecordingNode::class.java
                RecordingNode.values.clear()
                Language.reload(ctx)
                assertEquals(listOf("old"), RecordingNode.values)
                Language.languageFile.getValue("en").file.writeText(source.replace("old", "new"))
                RecordingNode.values.clear()
                Language.reload(ctx)
                assertEquals(listOf("old", "new"), RecordingNode.values)
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun testConcurrentHotReloadThreadSafety() {
        val ctx = newPluginContext(
            "LangHotReload",
            mapOf(
                "lang/zh_CN.yml" to """
                    banner: 'v1-{0}'
                    items:
                      - 'line1'
                      - 'line2'
                """.trimIndent()
            )
        )
        try {
            val releasedFile = ScopedContext.callWith(ctx) {
                Language.languageFile["zh_CN"]!!.file
            }
            val player = FakePlayerRecord("ConcUser", "zh_CN").asProxy()
            val handle = ScopedContext.callWith(ctx) { TranslatedString("banner", "fallback") }

            assertEquals("v1-ok", ScopedContext.callWith(ctx) { player.asLangText("banner", "ok") })

            // Modify released lang file on disk to v2
            releasedFile.writeText(
                """
                banner: 'v2-{0}'
                items:
                  - 'new1'
                  - 'new2'
                """.trimIndent(),
                StandardCharsets.UTF_8
            )

            // Hammer reload + concurrent reads across 8 threads
            val pool = Executors.newFixedThreadPool(8)
            try {
                val tasks = (0 until 24).map { idx ->
                    Callable {
                        if (idx % 3 == 0) {
                            Language.reload(ctx)
                        } else {
                            ScopedContext.runWith(ctx) {
                                val text = player.asLangText("banner", idx)
                                assertTrue(text == "v1-$idx" || text == "v2-$idx", "Unexpected text: $text")
                                val h = handle.get("zh_CN")
                                assertTrue(h == "v1-{0}" || h == "v2-{0}", "Unexpected handle: $h")
                            }
                        }
                    }
                }
                val futures = pool.invokeAll(tasks)
                futures.forEach { it.get(10, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

            // Final consistent state must be v2 and ColorTransfer must not be duplicated
            ScopedContext.runWith(ctx) {
                assertEquals("v2-final", player.asLangText("banner", "final"))
                assertEquals(1, Language.textTransfer.count { it === ColorTransfer })
            }
        } finally {
            ctx.close()
        }
    }
}

package taboolib.module.chat

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.common.runtime.MissingPluginContextException
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.module.chat.impl.AdventureComponent
import taboolib.module.chat.impl.DefaultComponent
import taboolib.module.chat.impl.ErrorSimpleComponent
import java.awt.Color
import java.nio.file.Path
import java.util.UUID

class MinecraftChatTest {

    @TempDir
    lateinit var tempDir: Path

    private fun newContext(id: String): PluginContext {
        return PluginContext(
            id,
            "1.0.0",
            tempDir.resolve(id).toFile().apply { mkdirs() },
            null,
            javaClass.classLoader,
            Any()
        )
    }

    @Test
    fun testHexColorStandardColorsAndEdgeCases() {
        // Legacy & codes and &r -> §f normalization
        assertEquals("§aHello §fWorld", "&aHello &rWorld".colored())
        assertEquals("Hello World", "&aHello &rWorld".uncolored())

        // HEX, RGB comma, RGB hyphen, English & Chinese named colors
        val hexColored = "&{#FF00AA}Hi".colored()
        assertTrue(hexColored.startsWith("§x"))
        assertEquals("Hi", hexColored.uncolored())

        val rgbComma = "&{255,000,128}Test".colored()
        assertTrue(rgbComma.startsWith("§x"))
        assertEquals("Test", rgbComma.uncolored())

        val rgbDash = "&{010-020-030}Dash".colored()
        assertTrue(rgbDash.startsWith("§x"))
        assertEquals("Dash", rgbDash.uncolored())

        assertEquals("Blue", "&{BLUE}Blue".colored().uncolored())
        assertEquals("红", "&{红}红".colored().uncolored())
        assertEquals(listOf("§aA", "§bB"), listOf("&aA", "&bB").colored())
        assertEquals(listOf("A", "B"), listOf("&aA", "&bB").uncolored())

        // Malformed RGB / HEX expressions must not crash with NumberFormatException / IllegalArgumentException
        assertDoesNotThrow { HexColor.translate("&{abc,def,ghi}Safe") }
        assertDoesNotThrow { HexColor.translate("&{999,000,000}Safe") }
        assertDoesNotThrow { HexColor.translate("&{#ZZZZZZ}Safe") }
        assertTrue(HexColor.translate("&{999,000,000}Safe").endsWith("Safe"))

        // parseToHexColor & gradient boundaries
        assertEquals(0xFF8800, "#FF8800".parseToHexColor())
        assertEquals(0xFF0080, "255,0,128".parseToHexColor())
        assertEquals(0x0A141E, "10-20-30".parseToHexColor())
        assertDoesNotThrow { "255,100".parseToHexColor() }
        assertDoesNotThrow { "255-100".parseToHexColor() }

        val grad = "ABCDEF".toGradientColor(listOf(0xFF0000, 0x0000FF))
        assertEquals("ABCDEF", grad.uncolored())
        assertTrue(grad.contains("§x"))

        // Empty text / empty color list / single color list
        assertEquals("", "".toGradientColor(listOf(0xFF0000, 0x00FF00)))
        assertEquals("Plain", "Plain".toGradientColor(emptyList()))
        assertEquals("Solo", "Solo".toGradientColor(listOf(0x112233)).uncolored())

        // List<Int>.gradientColor interpolation
        val colors = listOf(0x000000, 0xFFFFFF)
        assertEquals(0x000000, colors.gradientColor(0.0))
        assertEquals(0xFFFFFF, colors.gradientColor(1.0))
        assertEquals(0x7F7F7F, colors.gradientColor(0.5))
        assertEquals(0x123456, listOf(0x123456).gradientColor(0.5))
        assertThrows(IllegalArgumentException::class.java) { emptyList<Int>().gradientColor(0.5) }
    }

    @Test
    fun testDefaultComponentRichBuildAndJsonRoundTrip() {
        val child = Components.text("Nested").color(Color(0x12, 0x34, 0x56)).italic()
        val comp = Components.empty()
            .append("ClickMe")
            .color(StandardColors.GOLD)
            .bold()
            .underline()
            .hoverText(listOf("Line1", "Line2"))
            .clickRunCommand("/say hi")
            .clickInsertText("inserted")
            .append(" ")
            .append(child)
            .appendKeybind("key.jump")
            .appendScore("Steve", "kills")
            .appendSelector("@p")
            .appendTranslation("chat.type.text", "Steve", "Hello")

        assertTrue(comp is DefaultComponent)
        val raw = comp.toRawMessage()
        val json = JsonParser.parseString(raw)
        assertTrue(json.isJsonObject)
        assertTrue(raw.contains("/say hi"))
        assertTrue(raw.contains("inserted"))
        assertTrue(raw.contains("key.jump"))
        assertTrue(raw.contains("chat.type.text"))
        assertTrue(comp.toPlainText().contains("ClickMe"))
        assertTrue(comp.toPlainText().contains("Nested"))
        assertTrue(comp.toLegacyText().contains("ClickMe"))

        // Round-trip via Components.parseRaw
        val parsed = Components.parseRaw(raw)
        assertTrue(parsed is DefaultComponent)
        assertEquals(comp.toPlainText(), parsed.toPlainText())

        // Legacy RawMessage wrapper
        @Suppress("DEPRECATION")
        val legacy = RawMessage()
            .append("&aHello".colored())
            .hoverText("Hover")
            .openURL("https://example.com")
            .suggestCommand("/help")
            .copyToClipboard("copied")
            .changePage(2)
        assertTrue(legacy.toRawMessage().contains("https://example.com") || legacy.toRawMessage().contains("change_page"))
        assertEquals("Hello", legacy.toPlainText())
    }

    @Test
    fun testAdventureComponentRichBuildAndJsonRoundTrip() {
        val ctx = newContext("AdvRich")
        try {
            ScopedContext.runWith(ctx) {
                Components.useAdventure = true
                val entityUuid = UUID.randomUUID().toString()
                val child = Components.text("Child").color(Color(0xAA, 0xBB, 0xCC)).strikethrough()
                val comp = Components.empty()
                    .append("§aAdvText")
                    .bold()
                    .color(StandardColors.RESET) // regression: RESET has null java.awt.Color
                    .hoverText(listOf("H1", "H2"))
                    .clickSuggestCommand("/msg ")
                    .clickCopyToClipboard("clip")
                    .append(child)
                    .appendKeybind("key.sneak")
                    .appendScore("Alex", "deaths")
                    .appendSelector("@a")
                    .appendTranslation("death.attack.player", "Alex", "Zombie") // regression: String args
                    .append("Entity")
                    .hoverEntity(entityUuid, "minecraft:pig", "Piggy")

                assertTrue(comp is AdventureComponent)
                val raw = comp.toRawMessage()
                assertTrue(JsonParser.parseString(raw).isJsonObject)
                assertTrue(raw.contains("key.sneak"))
                assertTrue(raw.contains("death.attack.player"))
                assertTrue(raw.contains("Zombie"))
                assertTrue(comp.toPlainText().contains("AdvText"))
                assertTrue(comp.toPlainText().contains("Child"))

                val parsed = Components.parseRaw(raw)
                assertTrue(parsed is AdventureComponent)
                assertEquals(comp.toPlainText(), parsed.toPlainText())
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun testSimpleComponentNestedEscapesLinksAndGradient() {
        val src = """
            Prefix [Outer [\[Inner\]](cmd=/run;hover=@tip;b;c=#ff0000)](i) [Grad](g=#ff0000,#0000ff)
            @tip=[HoverTip](c=a)
        """.trimIndent()
        val parsed = Components.parseSimple(src)
        assertFalse(parsed is ErrorSimpleComponent)

        val built = parsed.buildColored()
        val raw = built.toRawMessage()
        assertTrue(raw.contains("/run"))
        assertTrue(raw.contains("HoverTip"))
        assertTrue(built.toPlainText().contains("[Inner]"))
        assertTrue(built.toPlainText().contains("Grad"))

        // Unclosed property produces ErrorSimpleComponent instead of crashing
        val malformed = Components.parseSimple("Broken [text](cmd=/test")
        assertTrue(malformed is ErrorSimpleComponent)
    }

    @Test
    fun testUseAdventurePluginContextIsolationAndUnloadCleanup() {
        // Off-stack read defaults to false; off-stack write fails fast
        assertNull(ScopedContext.currentOrNull())
        assertFalse(Components.useAdventure)
        assertThrows(MissingPluginContextException::class.java) {
            Components.useAdventure = true
        }

        val ctxA = newContext("ChatPluginA")
        val ctxB = newContext("ChatPluginB")
        try {
            // Plugin A enables Adventure, Plugin B stays default (false)
            ScopedContext.runWith(ctxA) {
                Components.useAdventure = true
                assertTrue(Components.useAdventure)
                assertTrue(Components.empty() is AdventureComponent)
                assertTrue(Components.parseRaw("""{"text":"A"}""") is AdventureComponent)
                assertTrue(Components.parseSimple("[Hello](b)").build() is AdventureComponent)
            }

            ScopedContext.runWith(ctxB) {
                assertFalse(Components.useAdventure)
                assertTrue(Components.empty() is DefaultComponent)
                assertTrue(Components.parseRaw("""{"text":"B"}""") is DefaultComponent)
                assertTrue(Components.parseSimple("[World](b)").build() is DefaultComponent)
            }

            // Verify explicit context accessor matches
            assertTrue(Components.isUseAdventure(ctxA))
            assertFalse(Components.isUseAdventure(ctxB))

            // Switch B to true too, then close A: A must clean up while B stays true
            ScopedContext.runWith(ctxB) {
                Components.useAdventure = true
            }
            ctxA.close()
            assertFalse(Components.isUseAdventure(ctxA))
            assertTrue(Components.isUseAdventure(ctxB))

            ScopedContext.runWith(ctxB) {
                assertTrue(Components.useAdventure)
                assertTrue(Components.empty() is AdventureComponent)
            }
        } finally {
            ctxA.close()
            ctxB.close()
        }
    }

    @Test
    fun testCrossImplementationComponentAppendAndHover() {
        val defaultChild = DefaultComponent().append("FromDefault")
        val advParent = AdventureComponent().append("Adv:").append(defaultChild).hoverText(defaultChild)
        assertTrue(advParent.toPlainText().contains("Adv:"))
        assertTrue(advParent.toPlainText().contains("FromDefault"))
        assertTrue(advParent.toRawMessage().contains("FromDefault"))

        val advChild = AdventureComponent().append("FromAdventure")
        val defaultParent = DefaultComponent().append("Def:").append(advChild).hoverText(advChild)
        assertTrue(defaultParent.toPlainText().contains("Def:"))
        assertTrue(defaultParent.toPlainText().contains("FromAdventure"))
        assertTrue(defaultParent.toRawMessage().contains("FromAdventure"))
    }
}

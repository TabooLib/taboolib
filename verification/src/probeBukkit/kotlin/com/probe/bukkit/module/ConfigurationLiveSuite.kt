package com.probe.bukkit.module

import taboolib.common.platform.function.getDataFolder
import taboolib.module.configuration.Config
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type
import taboolib.verification.probe.LiveAssert.assertEquals
import taboolib.verification.probe.LiveAssert.assertTrue
import taboolib.verification.probe.LiveCase
import taboolib.verification.probe.LiveSuite
import taboolib.verification.probe.LiveTestSuite
import java.io.File
import java.nio.charset.StandardCharsets

data class ProbeNestedRule(
    val key: String = "",
    val weight: Int = 0,
)

data class ProbeServerProfile(
    val name: String = "",
    val maxPlayers: Int = 0,
    val enabled: Boolean = false,
    val tags: List<String> = emptyList(),
    val rule: ProbeNestedRule = ProbeNestedRule(),
)

object ProbeConfigHolder {
    @Config("config.yml")
    lateinit var config: Configuration

    @Config("autoreload.yml", autoReload = true)
    lateinit var autoConfig: Configuration
}

@LiveTestSuite("module.basic.configuration", order = 100)
object ConfigurationLiveSuite : LiveSuite {

    @LiveCase("@Config releases bundled config.yml to plugin dataFolder and reloads live edits from disk")
    fun configInjectionAndDiskReload() {
        val file = File(getDataFolder(), "config.yml")
        assertTrue(file.isFile, "@Config must release config.yml to ${file.absolutePath}")
        assertEquals("ProbeBukkit", ProbeConfigHolder.config.getString("probe.name"))
        assertEquals(42, ProbeConfigHolder.config.getInt("probe.answer"))

        val original = file.readText(StandardCharsets.UTF_8)
        try {
            file.writeText("probe:\n  name: ReloadedProbe\n  answer: 99\n", StandardCharsets.UTF_8)
            ProbeConfigHolder.config.reload()
            assertEquals("ReloadedProbe", ProbeConfigHolder.config.getString("probe.name"))
            assertEquals(99, ProbeConfigHolder.config.getInt("probe.answer"))
        } finally {
            file.writeText(original, StandardCharsets.UTF_8)
            ProbeConfigHolder.config.reload()
        }
        assertEquals(42, ProbeConfigHolder.config.getInt("probe.answer"))
    }

    @LiveCase("Configuration.serialize/deserialize roundtrips structured Kotlin objects across YAML, JSON, TOML, and HOCON")
    fun objectSerializationMultiFormatRoundtrip() {
        val original = ProbeServerProfile(
            name = "alpha-node",
            maxPlayers = 128,
            enabled = true,
            tags = listOf("pvp", "survival"),
            rule = ProbeNestedRule(key = "drop-rate", weight = 7),
        )
        for (type in listOf(Type.YAML, Type.JSON, Type.TOML, Type.HOCON)) {
            val serialized = Configuration.empty(type).apply {
                Configuration.serialize(original, type).toMap().forEach { (k, v) -> set(k, v) }
            }
            val text = serialized.saveToString()
            val reloaded = Configuration.loadFromString(text, type)
            val restored = Configuration.deserialize<ProbeServerProfile>(reloaded)
            assertEquals(original, restored, "Roundtrip mismatch for format $type:\n$text")
        }
    }

    @LiveCase("@Config(autoReload=true) detects live disk edits automatically via FileWatcher without manual reload()")
    fun configAutoReloadViaFileWatcher() {
        val file = File(getDataFolder(), "autoreload.yml")
        assertTrue(file.isFile, "@Config(autoReload=true) must release autoreload.yml to ${file.absolutePath}")
        val original = file.readText(StandardCharsets.UTF_8)
        try {
            file.writeText("auto:\n  value: 77\n", StandardCharsets.UTF_8)
            val deadline = System.currentTimeMillis() + 3000L
            while (System.currentTimeMillis() < deadline && ProbeConfigHolder.autoConfig.getInt("auto.value") != 77) {
                Thread.sleep(100)
            }
            assertEquals(77, ProbeConfigHolder.autoConfig.getInt("auto.value"), "FileWatcher did not auto-reload disk edit within 3s")
        } finally {
            file.writeText(original, StandardCharsets.UTF_8)
            ProbeConfigHolder.autoConfig.reload()
        }
    }
}

package taboolib.verification.architecture

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import taboolib.verification.kit.VerificationIndex
import java.io.File

/**
 * L1 防腐门禁：
 * 1. 确保全仓每一个叶子模块都在验证体系中有明确归属；
 * 2. 校验每条登记引用的验证文件真实存在于磁盘，杜绝“幽灵条目/虚假覆盖”。
 */
class ModuleCoverageManifestSpec {

    private val index = VerificationIndex.load()

    data class CoverageEntry(
        val evidencePaths: List<String>,
        val note: String,
    )

    @Test
    fun `every leaf module in TabooLib is registered with real existing verification test files`() {
        val unregistered = index.moduleJars.keys.filterNot { it in VERIFIED_MODULES }.sorted()
        assertTrue(unregistered.isEmpty()) {
            "Found leaf module(s) not registered in ModuleCoverageManifestSpec:\n" +
                unregistered.joinToString("\n") { "  - $it" }
        }

        val missingFiles = ArrayList<String>()
        for ((module, entry) in VERIFIED_MODULES) {
            for (relPath in entry.evidencePaths) {
                val f = File(index.rootDir, relPath)
                if (!f.isFile) {
                    missingFiles += "  - $module -> missing $relPath"
                }
            }
        }
        assertTrue(missingFiles.isEmpty()) {
            "ModuleCoverageManifestSpec contains phantom/non-existent test references:\n${missingFiles.joinToString("\n")}"
        }
    }

    companion object {
        private fun entry(vararg paths: String, note: String = "") = CoverageEntry(paths.toList(), note)

        private const val ARCH_INV = "verification/src/test/kotlin/taboolib/verification/architecture/ArtifactInvariantsSpec.kt"
        private const val RT_RELOC = "verification/src/test/kotlin/taboolib/verification/runtime/RealArtifactRelocationSpec.kt"
        private const val LIVE_BUKKIT = "verification/src/liveTest/kotlin/taboolib/verification/live/RealBukkitLiveSpec.kt"
        private const val LIVE_APP = "verification/src/liveTest/kotlin/taboolib/verification/live/RealApplicationLiveSpec.kt"
        private const val MOD_APP_CHAIN = "verification/src/moduleTest/kotlin/taboolib/verification/module/ApplicationAndSubmitChainSpec.kt"
        private const val MOD_SCRIPT_MC = "verification/src/moduleTest/kotlin/taboolib/verification/module/ScriptChatMetricsPorticusSpec.kt"
        private const val MOD_DB_IOC = "verification/src/moduleTest/kotlin/taboolib/verification/module/DatabasePtcAndIocSpec.kt"

        private val VERIFIED_MODULES: Map<String, CoverageEntry> = linkedMapOf(
            // common
            "boot" to entry(ARCH_INV, RT_RELOC, LIVE_BUKKIT),
            "common-core" to entry(ARCH_INV, "verification/src/commonTest/kotlin/taboolib/verification/common/core/CoreLifecycleAndServiceSpec.kt", LIVE_BUKKIT, LIVE_APP),
            "common-util" to entry("verification/src/commonTest/kotlin/taboolib/verification/common/util/UtilAndLegacySpec.kt", "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/CoreAndInjectLiveSuite.kt"),
            "common-reflex" to entry(ARCH_INV),
            "common-legacy-api" to entry("verification/src/commonTest/kotlin/taboolib/verification/common/util/UtilAndLegacySpec.kt"),
            "common-platform-api" to entry(
                "verification/src/commonTest/kotlin/taboolib/verification/common/core/CoreLifecycleAndServiceSpec.kt",
                "verification/src/commonTest/kotlin/taboolib/verification/common/platform/EventAndCommandSpec.kt",
                "verification/src/commonTest/kotlin/taboolib/verification/common/platform/SyncDebounceThrottleSpec.kt",
                "verification/src/commonTest/kotlin/taboolib/verification/common/env/RuntimeEnvAssetsSpec.kt",
                "verification/src/commonTest/kotlin/taboolib/verification/common/inject/ClassVisitorMatrixSpec.kt",
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/CoreAndInjectLiveSuite.kt",
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/EventBusLiveSuite.kt",
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/CommandLiveSuite.kt",
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/ScheduleAndEnvLiveSuite.kt",
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/PlayerBotProbe.kt",
            ),
            "common-light-plugin" to entry(
                "verification/src/commonTest/kotlin/taboolib/verification/common/light/LightPluginGraphAndDescriptorSpec.kt",
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/MultiPluginAndLightLiveSuite.kt",
            ),
            "common-dev" to entry(LIVE_BUKKIT, note = "/taboo dev list, /taboo dev reload ProbeBukkit, /taboo light list"),
            // platform
            "platform-application" to entry(ARCH_INV, MOD_APP_CHAIN, LIVE_APP),
            "platform-bukkit-entry" to entry(ARCH_INV),
            "platform-bungee-entry" to entry(ARCH_INV),
            "platform-velocity-entry" to entry(ARCH_INV),
            "platform-afybroker-entry" to entry(ARCH_INV),
            "platform-application-entry" to entry(ARCH_INV),
            "platform-bukkit" to entry(ARCH_INV, LIVE_BUKKIT, "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/PlayerBotProbe.kt"),
            "platform-bukkit-xseries" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/module/BukkitUtilUiXSeriesLiveSuite.kt"),
            "platform-bungee" to entry(ARCH_INV, "platform/platform-bungee/src/test/kotlin/taboolib/platform/SharedBungeePlatformTest.kt"),
            "platform-velocity" to entry(ARCH_INV, "platform/platform-velocity/src/test/kotlin/taboolib/platform/SharedVelocityPlatformTest.kt"),
            "platform-afybroker" to entry(ARCH_INV, "platform/platform-afybroker/src/test/kotlin/taboolib/platform/SharedAfyBrokerPlatformTest.kt"),
            // basic
            "basic-configuration" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/ConfigurationLiveSuite.kt",
                "module/basic/basic-configuration/src/test/kotlin/taboolib/module/configuration/ConfigurationFormatAndIsolationTest.kt",
                LIVE_APP,
            ),
            "basic-submit-chain" to entry(MOD_APP_CHAIN, "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/ScheduleAndEnvLiveSuite.kt", LIVE_APP),
            // bukkit
            "bukkit-fake-op" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/common/PlayerBotProbe.kt", RT_RELOC),
            "bukkit-hook" to entry(RT_RELOC, note = "Requires external Vault/PAPI plugins for live hook"),
            "bukkit-navigation" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/module/BukkitUtilUiXSeriesLiveSuite.kt"),
            "bukkit-ui" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/BukkitUtilUiXSeriesLiveSuite.kt",
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/PlayerBotProbe.kt",
                "module/bukkit/bukkit-ui/src/test/kotlin/taboolib/module/ui/BukkitUiCoreTest.kt",
                "module/bukkit/bukkit-ui/src/test/kotlin/taboolib/module/ui/BukkitUiIsolationTest.kt",
            ),
            "bukkit-ui-12100" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/BukkitUtilUiXSeriesLiveSuite.kt",
                "module/bukkit/bukkit-ui/src/test/kotlin/taboolib/module/ui/BukkitUiCoreTest.kt",
            ),
            "bukkit-ui-legacy" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/module/BukkitUtilUiXSeriesLiveSuite.kt"),
            "bukkit-util" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/BukkitUtilUiXSeriesLiveSuite.kt",
                "module/bukkit/bukkit-util/src/test/kotlin/taboolib/platform/util/BukkitUtilCoreTest.kt",
                "module/bukkit/bukkit-util/src/test/kotlin/taboolib/platform/util/BukkitUtilIsolationTest.kt",
            ),
            // bukkit-nms
            "bukkit-nms" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/NmsLiveSuite.kt",
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/PlayerBotProbe.kt",
                "module/bukkit-nms/src/test/kotlin/taboolib/module/nms/MappingSharedTest.kt",
                "module/bukkit-nms/src/test/kotlin/taboolib/module/nms/RemapHelperAndReflexTest.kt",
                "module/bukkit-nms/src/test/kotlin/taboolib/module/nms/NmsMultiPluginIsolationTest.kt",
                "module/bukkit-nms/src/test/kotlin/taboolib/module/nms/LightPluginNmsTest.kt",
            ),
            "bukkit-nms-ai" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/NmsLiveSuite.kt",
                RT_RELOC,
            ),
            "bukkit-nms-data-serializer" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/module/NmsLiveSuite.kt"),
            "nms-data-serializer-26" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/module/NmsLiveSuite.kt"),
            "nms-data-serializer-12005" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/module/NmsLiveSuite.kt"),
            "nms-data-serializer-legacy" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/module/NmsLiveSuite.kt"),
            "bukkit-nms-legacy" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/module/NmsLiveSuite.kt"),
            "bukkit-nms-stable" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/NmsLiveSuite.kt",
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/common/PlayerBotProbe.kt",
                "module/bukkit-nms/bukkit-nms-stable/src/test/kotlin/taboolib/module/nms/NmsStableIsolationTest.kt",
            ),
            "bukkit-nms-tag" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/NmsLiveSuite.kt",
                "module/bukkit-nms/bukkit-nms-tag/src/test/kotlin/taboolib/module/nms/ItemTagUnitTest.kt",
            ),
            "bukkit-nms-tag-modern" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/module/NmsLiveSuite.kt"),
            "bukkit-nms-tag-legacy" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/module/NmsLiveSuite.kt"),
            // minecraft
            "minecraft-chat" to entry(
                MOD_SCRIPT_MC,
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/ChatAndI18nLiveSuite.kt",
                "module/minecraft/minecraft-chat/src/test/kotlin/taboolib/module/chat/MinecraftChatTest.kt",
            ),
            "minecraft-command-helper" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/common/CommandLiveSuite.kt"),
            "minecraft-effect" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/EffectAndMultiblocksLiveSuite.kt",
                "module/minecraft/minecraft-effect/src/test/kotlin/taboolib/module/effect/EffectGeometryAndMathTest.kt",
                "module/minecraft/minecraft-effect/src/test/kotlin/taboolib/module/effect/ParticleObjLifecycleTest.kt",
            ),
            "minecraft-i18n" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/ChatAndI18nLiveSuite.kt",
                "module/minecraft/minecraft-i18n/src/test/kotlin/taboolib/module/lang/MinecraftI18nTest.kt",
            ),
            "minecraft-kether" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/KetherLiveSuite.kt",
                "module/minecraft/minecraft-kether/src/test/kotlin/taboolib/module/kether/KetherSharedRegistryTest.kt",
                "module/minecraft/minecraft-kether/src/test/kotlin/taboolib/module/kether/KetherEngineAndIsolationTest.kt",
            ),
            "minecraft-metrics" to entry(MOD_SCRIPT_MC, "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/ChatAndI18nLiveSuite.kt"),
            "minecraft-multiblocks" to entry("verification/src/probeBukkit/kotlin/com/probe/bukkit/module/EffectAndMultiblocksLiveSuite.kt"),
            "minecraft-porticus" to entry(MOD_SCRIPT_MC, "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/ChatAndI18nLiveSuite.kt"),
            // database
            "database" to entry(
                "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/DatabaseAndPtcLiveSuite.kt",
                "module/database/src/test/java/taboolib/module/database/DatabaseTest.java",
                "module/database/src/test/kotlin/taboolib/module/database/CoreSqlDslTest.kt",
            ),
            "database-ptc" to entry(MOD_DB_IOC, "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/DatabaseAndPtcLiveSuite.kt", RT_RELOC),
            "database-h2" to entry(MOD_DB_IOC, RT_RELOC),
            "database-postgresql" to entry(RT_RELOC, note = "Requires external PostgreSQL server"),
            "database-ioc" to entry(MOD_DB_IOC, "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/DatabaseAndPtcLiveSuite.kt"),
            "database-player" to entry(
                RT_RELOC,
                "module/database/database-player/src/test/kotlin/taboolib/expansion/PlayerDatabaseTest.kt",
            ),
            "database-player-redis" to entry(
                RT_RELOC,
                "module/database/database-player-redis/src/test/kotlin/taboolib/expansion/PlayerRedisDatabaseTest.kt",
            ),
            "database-alkaid-redis" to entry(
                RT_RELOC,
                "module/database/database-alkaid-redis/src/test/kotlin/taboolib/expansion/AlkaidRedisTest.kt",
            ),
            "database-alkaid-redis-tool" to entry(
                RT_RELOC,
                "module/database/database-alkaid-redis-tool/src/test/kotlin/taboolib/expansion/tool/RedisCacheTest.kt",
            ),
            "database-lettuce-redis" to entry(
                RT_RELOC,
                "module/database/database-lettuce-redis/src/test/kotlin/taboolib/expansion/LettuceRedisTest.kt",
            ),
            // script & incision
            "script-javascript" to entry(MOD_SCRIPT_MC, RT_RELOC),
            "script-jexl" to entry(MOD_SCRIPT_MC, "verification/src/probeBukkit/kotlin/com/probe/bukkit/module/ChatAndI18nLiveSuite.kt"),
            "incision" to entry(
                RT_RELOC,
                "module/incision/src/test/kotlin/taboolib/module/incision/loader/BackendInstallLifecycleTest.kt",
                "module/incision/src/test/kotlin/taboolib/module/incision/runtime/MultiPluginSharedKernelIsolationTest.kt",
                "module/incision/src/test/kotlin/taboolib/module/incision/lifecycle/HotReloadClassLoaderGcTest.kt",
                "module/incision/src/test/kotlin/taboolib/module/incision/dsl/ThreadLocalSutureTest.kt",
                "module/incision/src/test/kotlin/taboolib/module/incision/runtime/IncisionConcurrencyStressTest.kt",
            ),
        )
    }
}

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.artifacts.ResolvedArtifact
import java.util.Properties

val reflexVersion: String by project
val asmVersion: String by project

// 解析 L2/L3 离线重定位与运行时所需的真实三方库（复用 Gradle 本地缓存，零外网依赖）
val relocationFixtures by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

// Bukkit API 仅用于 L2 真实重定位验证与探针编译
val serverApiFixtures by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

// ==================== 隔离 SourceSet 划分 ====================
// - main:          Host 侧共享测试底座（kit / live runner / contract）
// - probeSpi:      真服内探针共享协议（无 JUnit 依赖，打包进探针 JAR）
// - probeBukkit:   真服主探针插件（按模块拆分的 LiveSuite）
// - probePeer:     真服第二插件（双插件同 CorePool 隔离 / 同名类隔离 / IllegalAccess / 热重载宿主交接）
// - probeLightEco: 真服轻插件（经济提供方，无下游依赖）
// - probeLightShop:真服轻插件（商店消费方，depend: probe-light-eco）
// - probeApp:      独立 Application 平台真实进程探针
// - commonTest:    L2 快速纯 JVM 套件（仅挂 common:*，秒级反馈，不打全仓 shadowJar）
// - test:          L1 架构/字节码不变量 + L2 真实产物重定位
// - liveTest:      L3 真实服务端（Paper/Spigot）& 真实 App 进程端到端验证

val probeSpi by sourceSets.creating
val probeBukkit by sourceSets.creating
val probePeer by sourceSets.creating
val probeLightEco by sourceSets.creating
val probeLightShop by sourceSets.creating
val probeApp by sourceSets.creating
val commonTest by sourceSets.creating
val moduleTest by sourceSets.creating
val liveTest by sourceSets.creating

fun org.gradle.api.artifacts.dsl.DependencyHandler.projectClasses(path: String) =
    rootProject.project(path).sourceSets["main"].output

dependencies {
    // ---- main: Host 测试底座 ----
    implementation(kotlin("stdlib"))
    implementation(projectClasses(":common:boot"))
    implementation(projectClasses(":common:common-core"))
    implementation("org.ow2.asm:asm:$asmVersion")
    implementation("org.ow2.asm:asm-commons:$asmVersion")
    implementation("org.tabooproject.reflex:analyser:$reflexVersion")
    implementation("org.junit.jupiter:junit-jupiter-api:5.8.1")
    implementation("com.google.code.gson:gson:2.8.7")

    // ---- probeSpi: 真服内探针共享协议 ----
    "probeSpiCompileOnly"(kotlin("stdlib"))
    "probeSpiCompileOnly"(projectClasses(":common:common-core"))
    "probeSpiCompileOnly"(projectClasses(":common:common-util"))
    "probeSpiCompileOnly"(projectClasses(":common:common-platform-api"))
    "probeSpiCompileOnly"("org.tabooproject.reflex:reflex:$reflexVersion")
    "probeSpiCompileOnly"("org.tabooproject.reflex:analyser:$reflexVersion")
    "probeSpiCompileOnly"("com.google.code.gson:gson:2.8.7")

    // ---- probeBukkit: 真服全功能主探针 ----
    "probeBukkitCompileOnly"(probeSpi.output)
    "probeBukkitCompileOnly"(kotlin("stdlib"))
    "probeBukkitCompileOnly"("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    "probeBukkitCompileOnly"("org.tabooproject.reflex:reflex:$reflexVersion")
    "probeBukkitCompileOnly"("org.tabooproject.reflex:analyser:$reflexVersion")
    "probeBukkitCompileOnly"("com.google.code.gson:gson:2.8.7")
    "probeBukkitCompileOnly"("ink.ptms.core:v12110:12110:mapped")
    for (mod in listOf(
        ":common:boot",
        ":common:common-core",
        ":common:common-util",
        ":common:common-legacy-api",
        ":common:common-platform-api",
        ":common:common-light-plugin",
        ":common:common-dev",
        ":platform:platform-bukkit",
        ":platform:platform-bukkit-xseries",
        ":module:basic:basic-configuration",
        ":module:basic:basic-submit-chain",
        ":module:minecraft:minecraft-chat",
        ":module:minecraft:minecraft-i18n",
        ":module:minecraft:minecraft-kether",
        ":module:minecraft:minecraft-effect",
        ":module:minecraft:minecraft-multiblocks",
        ":module:minecraft:minecraft-command-helper",
        ":module:minecraft:minecraft-metrics",
        ":module:minecraft:minecraft-porticus",
        ":module:bukkit:bukkit-util",
        ":module:bukkit:bukkit-ui",
        ":module:bukkit:bukkit-navigation",
        ":module:bukkit:bukkit-fake-op",
        ":module:bukkit-nms",
        ":module:bukkit-nms:bukkit-nms-ai",
        ":module:bukkit-nms:bukkit-nms-legacy",
        ":module:bukkit-nms:bukkit-nms-tag",
        ":module:bukkit-nms:bukkit-nms-stable",
        ":module:bukkit-nms:bukkit-nms-data-serializer",
        ":module:database",
        ":module:database:database-ptc",
        ":module:database:database-ioc",
        ":module:script:script-jexl",
    )) {
        "probeBukkitCompileOnly"(projectClasses(mod))
    }
    "probeBukkitCompileOnly"("io.netty:netty-all:4.1.73.Final")
    "probeBukkitCompileOnly"("com.zaxxer:HikariCP:4.0.3")

    // ---- probePeer: 同服第二插件探针 ----
    "probePeerCompileOnly"(probeSpi.output)
    "probePeerCompileOnly"(kotlin("stdlib"))
    "probePeerCompileOnly"("org.tabooproject.reflex:reflex:$reflexVersion")
    "probePeerCompileOnly"("org.tabooproject.reflex:analyser:$reflexVersion")
    "probePeerCompileOnly"("ink.ptms.core:v12110:12110:mapped")
    for (mod in listOf(
        ":common:common-core",
        ":common:common-util",
        ":common:common-platform-api",
        ":common:common-light-plugin",
        ":platform:platform-bukkit",
        ":module:minecraft:minecraft-kether",
        ":module:bukkit-nms",
        ":module:bukkit-nms:bukkit-nms-stable",
        ":module:bukkit-nms:bukkit-nms-tag",
    )) {
        "probePeerCompileOnly"(projectClasses(mod))
    }

    // ---- probeLightEco & probeLightShop: 轻插件对 ----
    for (cfg in listOf("probeLightEcoCompileOnly", "probeLightShopCompileOnly")) {
        cfg(probeSpi.output)
        cfg(kotlin("stdlib"))
        cfg("org.tabooproject.reflex:reflex:$reflexVersion")
        cfg("org.tabooproject.reflex:analyser:$reflexVersion")
        cfg("ink.ptms.core:v12110:12110:mapped")
        for (mod in listOf(
            ":common:common-core",
            ":common:common-util",
            ":common:common-platform-api",
            ":common:common-light-plugin",
            ":platform:platform-bukkit",
            ":module:minecraft:minecraft-kether",
            ":module:bukkit-nms",
            ":module:bukkit-nms:bukkit-nms-stable",
            ":module:bukkit-nms:bukkit-nms-tag",
        )) {
            cfg(projectClasses(mod))
        }
    }
    "probeLightShopCompileOnly"(probeLightEco.output)

    // ---- probeApp: 独立 Application 平台探针 ----
    "probeAppCompileOnly"(probeSpi.output)
    "probeAppCompileOnly"(kotlin("stdlib"))
    "probeAppCompileOnly"("org.tabooproject.reflex:reflex:$reflexVersion")
    "probeAppCompileOnly"("org.tabooproject.reflex:analyser:$reflexVersion")
    "probeAppCompileOnly"("com.google.code.gson:gson:2.8.7")
    for (mod in listOf(
        ":common:boot",
        ":common:common-core",
        ":common:common-util",
        ":common:common-legacy-api",
        ":common:common-platform-api",
        ":platform:platform-application",
        ":module:basic:basic-configuration",
        ":module:basic:basic-submit-chain",
    )) {
        "probeAppCompileOnly"(projectClasses(mod))
    }
    "probeAppCompileOnly"("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")

    // ---- test (L1 架构不变量 + L2 真实重定位) ----
    testImplementation(sourceSets["main"].output)
    testImplementation(projectClasses(":common:boot"))
    testImplementation(projectClasses(":common:common-core"))
    testImplementation("org.ow2.asm:asm:$asmVersion")
    testImplementation("org.ow2.asm:asm-commons:$asmVersion")
    testImplementation("org.tabooproject.reflex:analyser:$reflexVersion")

    // ---- commonTest (L2 快速纯 JVM 套件，仅挂 common:*) ----
    "commonTestImplementation"(sourceSets["main"].output)
    "commonTestImplementation"(kotlin("stdlib"))
    "commonTestImplementation"("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    "commonTestImplementation"("com.google.guava:guava:21.0")
    "commonTestImplementation"("com.google.code.gson:gson:2.8.7")
    "commonTestImplementation"("org.apache.commons:commons-lang3:3.5")
    "commonTestImplementation"("org.ow2.asm:asm:$asmVersion")
    "commonTestImplementation"("org.ow2.asm:asm-commons:$asmVersion")
    "commonTestImplementation"("org.tabooproject.reflex:reflex:$reflexVersion")
    "commonTestImplementation"("org.tabooproject.reflex:analyser:$reflexVersion")
    "commonTestImplementation"("org.junit.jupiter:junit-jupiter-api:5.8.1")
    "commonTestRuntimeOnly"("org.junit.jupiter:junit-jupiter-engine:5.8.1")
    for (mod in listOf(
        ":common:boot",
        ":common:common-core",
        ":common:common-util",
        ":common:common-legacy-api",
        ":common:common-platform-api",
        ":common:common-light-plugin",
        ":common:common-dev",
    )) {
        "commonTestImplementation"(projectClasses(mod))
    }

    // ---- moduleTest (L2 快速纯 JVM 扩展模块套件：basic / script / minecraft / database / platform-application) ----
    "moduleTestImplementation"(sourceSets["main"].output)
    "moduleTestImplementation"(commonTest.output)
    "moduleTestImplementation"(kotlin("stdlib"))
    "moduleTestImplementation"("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    "moduleTestImplementation"("com.google.guava:guava:21.0")
    "moduleTestImplementation"("com.google.code.gson:gson:2.8.7")
    "moduleTestImplementation"("org.apache.commons:commons-lang3:3.5")
    "moduleTestImplementation"("org.apache.commons:commons-jexl3:3.2.1")
    "moduleTestImplementation"("org.openjdk.nashorn:nashorn-core:15.4")
    "moduleTestImplementation"("org.yaml:snakeyaml:2.6")
    "moduleTestImplementation"("com.typesafe:config:1.4.3")
    "moduleTestImplementation"("com.electronwill.night-config:core:3.6.7")
    "moduleTestImplementation"("com.electronwill.night-config:toml:3.6.7")
    "moduleTestImplementation"("com.electronwill.night-config:json:3.6.7")
    "moduleTestImplementation"("com.electronwill.night-config:hocon:3.6.7")
    "moduleTestImplementation"("net.minecrell:terminalconsoleappender:1.3.0")
    "moduleTestImplementation"("com.zaxxer:HikariCP:4.0.3")
    "moduleTestImplementation"("org.slf4j:slf4j-api:2.0.8")
    "moduleTestImplementation"("org.xerial:sqlite-jdbc:3.42.0.0")
    "moduleTestImplementation"("net.md-5:bungeecord-chat:1.20")
    "moduleTestImplementation"("org.ow2.asm:asm:$asmVersion")
    "moduleTestImplementation"("org.ow2.asm:asm-commons:$asmVersion")
    "moduleTestImplementation"("org.tabooproject.reflex:reflex:$reflexVersion")
    "moduleTestImplementation"("org.tabooproject.reflex:analyser:$reflexVersion")
    "moduleTestImplementation"("org.junit.jupiter:junit-jupiter-api:5.8.1")
    "moduleTestRuntimeOnly"("org.junit.jupiter:junit-jupiter-engine:5.8.1")
    for (mod in listOf(
        ":common:boot",
        ":common:common-core",
        ":common:common-util",
        ":common:common-legacy-api",
        ":common:common-platform-api",
        ":platform:platform-application",
        ":module:basic:basic-configuration",
        ":module:basic:basic-submit-chain",
        ":module:minecraft:minecraft-chat",
        ":module:minecraft:minecraft-metrics",
        ":module:minecraft:minecraft-porticus",
        ":module:database",
        ":module:database:database-h2",
        ":module:database:database-ptc",
        ":module:database:database-ioc",
        ":module:script:script-jexl",
        ":module:script:script-javascript",
    )) {
        "moduleTestImplementation"(projectClasses(mod))
    }

    // ---- liveTest (L3 真实服务端 & 真实进程 E2E 宿主驱动) ----
    "liveTestImplementation"(sourceSets["main"].output)
    "liveTestImplementation"(projectClasses(":common:boot"))
    "liveTestImplementation"(projectClasses(":common:common-core"))
    "liveTestImplementation"(kotlin("stdlib"))
    "liveTestImplementation"("org.ow2.asm:asm:$asmVersion")
    "liveTestImplementation"("org.ow2.asm:asm-commons:$asmVersion")
    "liveTestImplementation"("org.tabooproject.reflex:analyser:$reflexVersion")
    "liveTestImplementation"("com.google.code.gson:gson:2.8.7")
    "liveTestImplementation"("org.junit.jupiter:junit-jupiter-api:5.8.1")
    "liveTestRuntimeOnly"("org.junit.jupiter:junit-jupiter-engine:5.8.1")

    // ---- 离线本地仓库依赖夹具 ----
    relocationFixtures("org.jetbrains.kotlin:kotlin-stdlib:1.8.22")
    relocationFixtures("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.22")
    relocationFixtures("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.7.3")
    relocationFixtures("org.tabooproject.reflex:reflex:$reflexVersion")
    relocationFixtures("org.tabooproject.reflex:analyser:$reflexVersion")
    relocationFixtures("org.ow2.asm:asm:$asmVersion")
    relocationFixtures("org.ow2.asm:asm-commons:$asmVersion")
    relocationFixtures("org.yaml:snakeyaml:2.6")
    relocationFixtures("com.typesafe:config:1.4.3")
    relocationFixtures("com.electronwill.night-config:core:3.6.7")
    relocationFixtures("com.electronwill.night-config:toml:3.6.7")
    relocationFixtures("com.electronwill.night-config:json:3.6.7")
    relocationFixtures("com.electronwill.night-config:hocon:3.6.7")
    relocationFixtures("org.apache.commons:commons-lang3:3.5")
    relocationFixtures("org.apache.commons:commons-jexl3:3.2.1")
    relocationFixtures("net.bytebuddy:byte-buddy:1.14.9")
    relocationFixtures("com.zaxxer:HikariCP:4.0.3")
    relocationFixtures("org.slf4j:slf4j-api:2.0.8")
    relocationFixtures("com.mysql:mysql-connector-j:8.4.0")

    serverApiFixtures("ink.ptms.core:v12110:12110:mapped")
    serverApiFixtures("io.paper:folia-api:1.21.4")
    serverApiFixtures("net.md-5:bungeecord-chat:1.20")
    serverApiFixtures("net.kyori:adventure-api:4.9.2")
    serverApiFixtures("com.google.guava:guava:21.0")
    serverApiFixtures("com.google.code.gson:gson:2.8.7")
    serverApiFixtures("org.apache.commons:commons-lang3:3.5")
    serverApiFixtures("org.apache.logging.log4j:log4j-api:2.14.1")
}

// 收集全部叶子模块（带 src/main 且排除 userspace/e2e-harness/verification）
val leafProjects = rootProject.subprojects.filter { p ->
    p.name != "verification" &&
        p.name != "e2e-harness" &&
        (p.file("src/main").exists() || p.path == ":common:common-reflex")
}

val generateVerificationIndex by tasks.registering {
    val indexFile = layout.buildDirectory.file("generated/verification-index.properties")
    val stagedDir = layout.buildDirectory.dir("staged-modules")
    outputs.file(indexFile)
    outputs.dir(stagedDir)
    outputs.upToDateWhen { false }
    dependsOn(leafProjects.map { it.tasks.named("shadowJar") })
    doLast {
        val stageRoot = stagedDir.get().asFile
        stageRoot.mkdirs()
        val props = Properties()
        props.setProperty("taboolib.version", rootProject.version.toString())
        props.setProperty("taboolib.rootDir", rootProject.projectDir.absolutePath)
        for (p in leafProjects) {
            val jar = (p.tasks.named("shadowJar").get() as ShadowJar).archiveFile.get().asFile
            val artifactId = if (p.ext.has("publishId")) p.ext.get("publishId").toString() else p.name
            val staged = File(stageRoot, jar.name)
            jar.copyTo(staged, overwrite = true)
            props.setProperty("module.$artifactId", staged.absolutePath)
        }
        val fixtureEntries = relocationFixtures.resolvedConfiguration.resolvedArtifacts.map { art: ResolvedArtifact ->
            val id = art.moduleVersion.id
            "${id.group}:${id.name}:${id.version}=${art.file.absolutePath}"
        }
        props.setProperty("fixtures.deps", fixtureEntries.joinToString("\n"))
        props.setProperty("fixtures.serverApi", serverApiFixtures.files.joinToString(File.pathSeparator) { it.absolutePath })
        val target = indexFile.get().asFile
        target.parentFile.mkdirs()
        target.outputStream().use { out -> props.store(out, "TabooLib Verification Index") }
    }
}

// 声明探针编译依赖对应的模块 classes，确保修改任意模块源码后 probe 自动重编
val probeCompiledDeps = listOf(
    ":common:boot:classes",
    ":common:common-core:classes",
    ":common:common-util:classes",
    ":common:common-legacy-api:classes",
    ":common:common-platform-api:classes",
    ":common:common-light-plugin:classes",
    ":common:common-dev:classes",
    ":platform:platform-bukkit:classes",
    ":platform:platform-bukkit-xseries:classes",
    ":platform:platform-application:classes",
    ":module:basic:basic-configuration:classes",
    ":module:basic:basic-submit-chain:classes",
    ":module:minecraft:minecraft-chat:classes",
    ":module:minecraft:minecraft-i18n:classes",
    ":module:minecraft:minecraft-kether:classes",
    ":module:minecraft:minecraft-effect:classes",
    ":module:minecraft:minecraft-multiblocks:classes",
    ":module:minecraft:minecraft-command-helper:classes",
    ":module:minecraft:minecraft-metrics:classes",
    ":module:minecraft:minecraft-porticus:classes",
    ":module:bukkit:bukkit-util:classes",
    ":module:bukkit:bukkit-ui:classes",
    ":module:bukkit:bukkit-navigation:classes",
    ":module:bukkit:bukkit-fake-op:classes",
    ":module:bukkit-nms:classes",
    ":module:bukkit-nms:bukkit-nms-ai:classes",
    ":module:bukkit-nms:bukkit-nms-legacy:classes",
    ":module:bukkit-nms:bukkit-nms-tag:classes",
    ":module:bukkit-nms:bukkit-nms-stable:classes",
    ":module:bukkit-nms:bukkit-nms-data-serializer:classes",
    ":module:database:classes",
    ":module:database:database-ptc:classes",
    ":module:database:database-ioc:classes",
    ":module:script:script-jexl:classes",
)
for (probeTask in listOf(
    "compileProbeSpiKotlin",
    "compileProbeBukkitKotlin",
    "compileProbePeerKotlin",
    "compileProbeLightEcoKotlin",
    "compileProbeLightShopKotlin",
    "compileProbeAppKotlin",
)) {
    tasks.named(probeTask) {
        dependsOn(probeCompiledDeps)
    }
}

tasks.named("compileCommonTestKotlin") {
    dependsOn(
        ":common:boot:classes",
        ":common:common-core:classes",
        ":common:common-util:classes",
        ":common:common-legacy-api:classes",
        ":common:common-platform-api:classes",
        ":common:common-light-plugin:classes",
        ":common:common-dev:classes",
    )
}

tasks.named("compileModuleTestKotlin") {
    dependsOn(
        "compileCommonTestKotlin",
        ":common:boot:classes",
        ":common:common-core:classes",
        ":common:common-util:classes",
        ":common:common-legacy-api:classes",
        ":common:common-platform-api:classes",
        ":platform:platform-application:classes",
        ":module:basic:basic-configuration:classes",
        ":module:basic:basic-submit-chain:classes",
        ":module:minecraft:minecraft-chat:classes",
        ":module:minecraft:minecraft-metrics:classes",
        ":module:minecraft:minecraft-porticus:classes",
        ":module:database:classes",
        ":module:database:database-h2:classes",
        ":module:database:database-ptc:classes",
        ":module:database:database-ioc:classes",
        ":module:script:script-jexl:classes",
        ":module:script:script-javascript:classes",
    )
}

// L1 架构不变量 + L2 真实重定位验证（默认 test 任务）
tasks.named<Test>("test") {
    dependsOn(generateVerificationIndex)
    dependsOn(":common:boot:classes", ":common:common-core:classes")
    systemProperty(
        "taboolib.verification.index",
        layout.buildDirectory.file("generated/verification-index.properties").get().asFile.absolutePath,
    )
    maxHeapSize = "1g"
}

// L2 快速纯 JVM 套件（不打 50 个 shadowJar，修改 common 后秒级反馈）
val commonTestTask = tasks.register<Test>("commonTest") {
    group = "verification"
    description = "Runs fast pure-JVM regression suite for all TabooLib common modules."
    testClassesDirs = commonTest.output.classesDirs
    classpath = commonTest.runtimeClasspath
    useJUnitPlatform()
    maxHeapSize = "1g"
}

// L2 快速纯 JVM 扩展模块套件（不打 50 个 shadowJar，秒级覆盖 submit-chain/script/chat/metrics/porticus/database/app）
val moduleTestTask = tasks.register<Test>("moduleTest") {
    group = "verification"
    description = "Runs fast pure-JVM regression suite for TabooLib modules (basic, script, minecraft, database, application)."
    testClassesDirs = moduleTest.output.classesDirs
    classpath = moduleTest.runtimeClasspath
    useJUnitPlatform()
    maxHeapSize = "1g"
}

// L3 真实服务端（Paper/Spigot）& 真实独立进程 E2E 验证
val liveTestTask = tasks.register<Test>("liveTest") {
    group = "verification"
    description = "Runs real-environment E2E verification against real Paper/Spigot servers and Application process."
    testClassesDirs = liveTest.output.classesDirs
    classpath = liveTest.runtimeClasspath
    useJUnitPlatform()
    dependsOn(
        generateVerificationIndex,
        "probeSpiClasses",
        "probeBukkitClasses",
        "probePeerClasses",
        "probeLightEcoClasses",
        "probeLightShopClasses",
        "probeAppClasses",
    )
    systemProperty(
        "taboolib.verification.index",
        layout.buildDirectory.file("generated/verification-index.properties").get().asFile.absolutePath,
    )
    val probeMap = mapOf(
        "spi" to probeSpi,
        "bukkit" to probeBukkit,
        "peer" to probePeer,
        "lightEco" to probeLightEco,
        "lightShop" to probeLightShop,
        "app" to probeApp,
    )
    for ((name, ss) in probeMap) {
        val dirs = (ss.output.classesDirs.files + listOfNotNull(ss.output.resourcesDir))
            .joinToString(File.pathSeparator) { it.absolutePath }
        systemProperty("taboolib.probe.output.$name", dirs)
    }
    project.findProperty("mcTargets")?.toString()?.let {
        systemProperty("taboolib.live.targets", it)
    }
    project.findProperty("probeFilter")?.toString()?.let {
        systemProperty("taboolib.live.filter", it)
    }
    project.findProperty("withBot")?.toString()?.let {
        systemProperty("taboolib.live.bot", it)
    }
    testLogging {
        showStandardStreams = true
    }
    maxHeapSize = "1g"
}

tasks.named("check") {
    dependsOn(commonTestTask, moduleTestTask)
}

tasks.register("verifyAll") {
    group = "verification"
    description = "Runs full TabooLib verification pyramid: arch/relocation (test) + commonTest + moduleTest + liveTest."
    dependsOn(tasks.named("test"), commonTestTask, moduleTestTask, liveTestTask)
}

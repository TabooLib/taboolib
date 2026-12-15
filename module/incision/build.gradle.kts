val asmVersion: String by project

dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":platform:platform-bukkit"))
    // 可选 — 检测到时启用 NMS NameResolver
    compileOnly(project(":module:bukkit-nms"))
    // ASM
    compileOnly("org.ow2.asm:asm:$asmVersion")
    compileOnly("org.ow2.asm:asm-commons:$asmVersion")
    compileOnly("org.ow2.asm:asm-util:$asmVersion")
    // self-attach 默认路径
    compileOnly("net.bytebuddy:byte-buddy-agent:1.14.18")
    // 测试
    testImplementation(project(":common:common-core"))
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    // BodiesClassGenerator 在运行期直接使用 ASM，测试需要 ASM 运行时
    testImplementation("org.ow2.asm:asm:$asmVersion")
    testImplementation("org.ow2.asm:asm-commons:$asmVersion")
    testImplementation("org.ow2.asm:asm-util:$asmVersion")
}

tasks.test {
    useJUnitPlatform()
    val baseline = providers.environmentVariable("INCISION_BASELINE_CLASSES")
    if (baseline.isPresent) inputs.dir(baseline.get())
}

// 独立 Gate 快测，只打包实际模块、夹具及 Kotlin 运行库，不发布到 Maven。
val smokeStdlib = configurations.testRuntimeClasspath.get().filter { it.name.startsWith("kotlin-stdlib-") }
tasks.register<Jar>("gateSmokeJar") {
    group = "verification"
    archiveFileName.set("incision-gate-smoke.jar")
    destinationDirectory.set(layout.buildDirectory.dir("smoke"))
    manifest.attributes["Main-Class"] = "taboolib.module.incision.gate.GateSmoke"
    from(sourceSets.main.get().output) {
        include("taboolib/module/incision/gate/**", "taboolib/module/incision/diagnostic/**", "taboolib/module/incision/api/**")
    }
    from(sourceSets.test.get().output) { include("**/GateSmoke*.class") }
    from({ smokeStdlib.map { zipTree(it) } }) { include("kotlin/**") }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

// Test-only executable; the packaged agent is used by a fresh JVM, never by the Gradle daemon.
val standaloneAgent = configurations.detachedConfiguration(dependencies.create("net.bytebuddy:byte-buddy-agent:1.14.18"))
tasks.register<Jar>("standaloneJar") {
    group = "verification"
    archiveFileName.set("incision-standalone.jar")
    destinationDirectory.set(layout.buildDirectory.dir("standalone"))
    manifest.attributes(mapOf(
        "Main-Class" to "taboolib.module.incision.standalone.Standalone",
        "Premain-Class" to "net.bytebuddy.agent.Installer",
        "Can-Retransform-Classes" to "true",
        "Can-Redefine-Classes" to "true"
    ))
    from(sourceSets.main.get().output)
    from(sourceSets.test.get().output) {
        include("**/standalone/**", "**/gate/GateSmoke*.class")
    }
    from(rootProject.project(":common:boot").sourceSets["main"].output) { include("taboolib/boot/**") }
    val libraries = configurations.testRuntimeClasspath.get().filter {
        it.extension == "jar" && (it.name.startsWith("asm-") || it.name.startsWith("kotlin-stdlib-"))
    } + standaloneAgent
    from({ libraries.map { zipTree(it) } }) {
        include("kotlin/**", "org/objectweb/asm/**", "net/bytebuddy/agent/**", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

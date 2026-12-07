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
}

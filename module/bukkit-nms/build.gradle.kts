val asmVersion: String by project

dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":platform:platform-bukkit"))
    // 服务端
    compileOnly("ink.ptms.core:v12104:12104:mapped")
    compileOnly("ink.ptms.core:v11604:11604")
    // 数据包
    compileOnly("io.netty:netty-all:4.1.73.Final")
    // Reflex Remapper
    compileOnly("org.ow2.asm:asm:$asmVersion")
    compileOnly("org.ow2.asm:asm-util:$asmVersion")
    compileOnly("org.ow2.asm:asm-commons:$asmVersion")
    testImplementation(rootProject.project(":common:boot").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-light-plugin").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-dev").sourceSets["main"].output)
    testImplementation(rootProject.project(":platform:platform-bukkit").sourceSets["main"].output)
    testImplementation("ink.ptms.core:v12104:12104:mapped")
    testImplementation("io.paper:folia-api:1.21.4")
    testImplementation("io.netty:netty-all:4.1.73.Final")
    testImplementation("org.ow2.asm:asm:$asmVersion")
    testImplementation("org.ow2.asm:asm-commons:$asmVersion")
    testImplementation("org.yaml:snakeyaml:2.2")
}

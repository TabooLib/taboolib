@file:Suppress("GradlePackageUpdate", "VulnerableLibrariesLocal")


repositories {
    maven { url = uri("https://jitpack.io") }
}

dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-legacy-api"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":module:basic:basic-configuration"))
    compileOnly(project(":module:minecraft:minecraft-chat"))
    compileOnly(project(":module:minecraft:minecraft-i18n")) // 注册 TypeBossBar
    compileOnly(project(":platform:platform-bukkit"))
    // 服务端
    compileOnly("ink.ptms.core:v12111:12111-minimize:universal")
    compileOnly("ink.ptms.core:v12101:12101-minimize:universal")
    compileOnly("ink.ptms.core:v11200:11200-minimize")
    // 单元测试
    testImplementation(rootProject.project(":common:boot").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-legacy-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":platform:platform-bukkit").sourceSets["main"].output)
    testImplementation(rootProject.project(":platform:platform-bukkit-xseries").sourceSets["main"].output)
    testImplementation(rootProject.project(":module:minecraft:minecraft-chat").sourceSets["main"].output)
    testImplementation("ink.ptms.core:v12104:12104:mapped")
    testImplementation("net.md-5:bungeecord-chat:1.17")
    testImplementation("org.yaml:snakeyaml:2.2")
}
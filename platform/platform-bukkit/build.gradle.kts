@file:Suppress("GradlePackageUpdate", "VulnerableLibrariesLocal")

val asmVersion: String by project

repositories {
    maven { url = uri("https://jitpack.io") }
    maven { url = uri("https://libraries.minecraft.net") }
    maven { url = uri("https://repo.papermc.io/repository/maven-public/") }
}

dependencies {
    testImplementation(project(":platform:platform-bukkit-entry"))
    compileOnly(project(":common:boot"))
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":common:common-light-plugin"))
    compileOnly(project(":common:common-dev"))
    compileOnly(project(":common:common-util"))
    compileOnlyApi(project(":platform:platform-bukkit-xseries"))

    // 服务端
    compileOnly("ink.ptms.core:v12110:12110:mapped")
    compileOnly("ink.ptms.core:v12104:12104:universal")
    compileOnly("io.paper:folia-api:1.21.4")
    compileOnly("net.md-5:bungeecord-chat:1.20")

    // 用于处理命令
    // ClassCastException: Cannot cast java.lang.String to net.kyori.adventure.text.Component
    compileOnly("net.kyori:adventure-api:4.9.2")
    // Mojang API
    compileOnly("com.mojang:brigadier:1.0.18")

    testImplementation(rootProject.project(":platform:platform-bukkit-xseries").sourceSets["main"].output)

    // 平台层集成测试依赖（直接消费未经过 shadowJar 重定位的 main 输出，与测试类路径上的 org.tabooproject.reflex 和正常 kotlin-stdlib 保持一致）
    testImplementation(rootProject.project(":common:boot").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-light-plugin").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-dev").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-legacy-api").sourceSets["main"].output)
    testImplementation("ink.ptms.core:v12110:12110:mapped")
    testImplementation("io.paper:folia-api:1.21.4")
    testImplementation("net.md-5:bungeecord-chat:1.20")
    testImplementation("net.kyori:adventure-api:4.9.2")
    testImplementation("org.ow2.asm:asm:$asmVersion")
    testImplementation("org.ow2.asm:asm-commons:$asmVersion")
    testImplementation("org.yaml:snakeyaml:2.2")
    testImplementation("io.netty:netty-all:5.0.0.Alpha2")
}

tasks.test {
    dependsOn(
        ":common:boot:classes",
        ":common:common-core:classes",
        ":common:common-core:shadowJar",
        ":common:common-platform-api:classes",
        ":common:common-light-plugin:classes",
        ":common:common-light-plugin:processResources",
        ":common:common-dev:classes",
        ":common:common-util:classes",
        ":common:common-legacy-api:classes",
        ":module:basic:basic-configuration:classes",
        ":module:bukkit:bukkit-util:classes",
        ":module:bukkit-nms:classes",
        ":module:bukkit-nms:processResources"
    )
    systemProperty("taboolib.test.coreJar", project(":common:common-core").tasks.named("shadowJar").get().outputs.files.singleFile.absolutePath)
}

tasks.register("printTestClasspath") {
    dependsOn(
        "testClasses",
        ":common:boot:classes",
        ":common:common-core:classes",
        ":common:common-platform-api:classes",
        ":common:common-util:classes"
    )
    doLast {
        println("TABOOLIB_TEST_CP=" + sourceSets["test"].runtimeClasspath.asPath)
    }
}

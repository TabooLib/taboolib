import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-legacy-api"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":common:common-util"))
    // 用于支持颜色转换
    compileOnly(project(":module:minecraft:minecraft-chat"))
    // 基本库（运行期由 ConfigLoader 上的 @RuntimeDependencies 按需下载并重定位挂载至共享 CorePool）
    compileOnly("org.yaml:snakeyaml:2.6")
    compileOnly("com.typesafe:config:1.4.3")
    compileOnly("com.electronwill.night-config:core:3.6.7")
    compileOnly("com.electronwill.night-config:toml:3.6.7")
    compileOnly("com.electronwill.night-config:json:3.6.7")
    compileOnly("com.electronwill.night-config:hocon:3.6.7")
    implementation("com.electronwill.night-config:core-conversion:6.0.0")

    // 测试（使用未重定位的 main sourceSet 输出，避免与 shadowJar 的 reflex 重定位签名错位）
    testImplementation(rootProject.project(":common:boot").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-legacy-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation("org.yaml:snakeyaml:2.6")
    testImplementation("com.typesafe:config:1.4.3")
    testImplementation("com.electronwill.night-config:core:3.6.7")
    testImplementation("com.electronwill.night-config:toml:3.6.7")
    testImplementation("com.electronwill.night-config:json:3.6.7")
    testImplementation("com.electronwill.night-config:hocon:3.6.7")
}

repositories {
    mavenCentral()
}

tasks {
    withType<ShadowJar> {
        dependencies {
            include(dependency("com.electronwill.night-config:core-conversion:6.0.0"))
        }
        // nightconfig
        relocate("com.electronwill.nightconfig.core.conversion", "taboolib.library.configuration")
        relocate("com.electronwill.nightconfig", "com.electronwill.nightconfig_3_6_7")
        // snakeyaml
        relocate("org.yaml.snakeyaml", "org.yaml.snakeyaml_2_6")
    }
    withType<Test> {
        dependsOn(project(":common:common-util").tasks.named("shadowJar"))
    }
}

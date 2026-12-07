dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":module:minecraft:minecraft-chat"))
    compileOnly(project(":module:bukkit-nms"))
    compileOnly(project(":module:bukkit:bukkit-util"))
    compileOnly(project(":platform:platform-bukkit"))
    // 服务端
    compileOnly("ink.ptms.core:v11904:11904-minimize:mapped")
    compileOnly("ink.ptms.core:v11600:11600-minimize")
    compileOnly("ink.ptms.core:v11200:11200-minimize")
    compileOnly("ink.ptms.core:v10900:10900")
    // 降低依赖权重 避免编译报错
    compileOnly("ink.ptms.core:v12104:12104-minimize:mapped")
    compileOnly("ink.ptms.core:v260100:260100-minimize")
    // 版本实现
    compileOnly(project(":module:bukkit:bukkit-ui:bukkit-ui-12100"))
    compileOnly(project(":module:bukkit:bukkit-ui:bukkit-ui-legacy"))
    // 单元测试
    testImplementation(rootProject.project(":common:boot").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":platform:platform-bukkit").sourceSets["main"].output)
    testImplementation(rootProject.project(":platform:platform-bukkit-xseries").sourceSets["main"].output)
    testImplementation(rootProject.project(":module:minecraft:minecraft-chat").sourceSets["main"].output)
    testImplementation(rootProject.project(":module:bukkit-nms").sourceSets["main"].output)
    testImplementation(rootProject.project(":module:bukkit:bukkit-util").sourceSets["main"].output)
    testImplementation(project(":module:bukkit:bukkit-ui:bukkit-ui-12100"))
    testImplementation(project(":module:bukkit:bukkit-ui:bukkit-ui-legacy"))
    testImplementation("ink.ptms.core:v12104:12104:mapped")
    testImplementation("org.yaml:snakeyaml:2.2")
}
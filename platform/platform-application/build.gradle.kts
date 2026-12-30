
dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:boot"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    testImplementation(rootProject.project(":common:boot").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    // 工具
    implementation("net.minecrell:terminalconsoleappender:1.3.0")
}
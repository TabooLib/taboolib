
dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:boot"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    // 工具
    implementation("net.minecrell:terminalconsoleappender:1.3.0")
}
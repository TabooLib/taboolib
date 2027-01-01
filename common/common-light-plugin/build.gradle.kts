dependencies {
    compileOnly(project(":common:boot"))
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    // 测试使用未重定位的 main sourceSet 输出，避免与 shadowJar 的 reflex 重定位签名错位
    testImplementation(rootProject.project(":common:boot").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
}

dependencies {
    compileOnly(project(":common:boot"))
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    testImplementation(project(":common:common-core"))
    testImplementation(project(":common:common-util"))
    testImplementation(project(":common:common-platform-api"))
}

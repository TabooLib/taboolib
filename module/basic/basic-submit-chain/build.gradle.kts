
dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-platform-api"))
    testImplementation(project(":common:common-core"))
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
}
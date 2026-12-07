
dependencies {
    testImplementation(project(":platform:platform-bungee-entry"))
    compileOnly(project(":common:boot"))
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":common:common-dev"))
    compileOnly("net.md_5.bungee:BungeeCord:1")

    testImplementation(rootProject.project(":common:boot").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-light-plugin").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-dev").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation("net.md_5.bungee:BungeeCord:1")
    testImplementation("org.yaml:snakeyaml:2.2")
}

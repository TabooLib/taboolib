
dependencies {
    testImplementation(project(":platform:platform-afybroker-entry"))
    compileOnly(project(":common:boot"))
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":common:common-dev"))
    compileOnly("com.github.AfyerDev.AfyBroker:afybroker-server:f6261eab2a")
    compileOnly("org.slf4j:slf4j-api:1.7.32")

    testImplementation(rootProject.project(":common:boot").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-light-plugin").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-dev").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation("com.github.AfyerDev.AfyBroker:afybroker-server:f6261eab2a")
    testImplementation("org.slf4j:slf4j-api:1.7.32")
}

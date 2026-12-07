dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":module:database"))
    compileOnly(project(":module:basic:basic-configuration"))
    compileOnly("ink.ptms.core:v11701:11701-minimize:universal")

    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-legacy-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":module:database").sourceSets["main"].output)
    testImplementation(rootProject.project(":module:basic:basic-configuration").sourceSets["main"].output)
    testImplementation("ink.ptms.core:v12104:12104:universal")
    testImplementation("net.md-5:bungeecord-chat:1.20")
    testImplementation("com.zaxxer:HikariCP:4.0.3")
    testImplementation("org.xerial:sqlite-jdbc:3.42.0.0")
    testImplementation("org.yaml:snakeyaml:2.6")
    testImplementation("com.electronwill.night-config:core:3.6.7")
    testImplementation("com.electronwill.night-config:core-conversion:6.0.0")
}

tasks.withType<Test> {
    dependsOn(
        ":common:common-core:classes",
        ":common:common-util:classes",
        ":common:common-legacy-api:classes",
        ":common:common-platform-api:classes",
        ":module:database:classes",
        ":module:database:processResources",
        ":module:basic:basic-configuration:classes",
    )
}
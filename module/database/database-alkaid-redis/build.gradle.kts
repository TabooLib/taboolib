import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

dependencies {
    compileOnly("redis.clients:jedis:4.2.3")
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":module:basic:basic-configuration"))

    testImplementation("redis.clients:jedis:4.2.3")
    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-legacy-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":module:basic:basic-configuration").sourceSets["main"].output)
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
        ":module:basic:basic-configuration:classes",
    )
}

tasks {
    withType<ShadowJar> {
        relocate("redis.clients.jedis.", "redis.clients.jedis_4_2_30.")
        relocate("com.electronwill.nightconfig.core.conversion", "taboolib.library.configuration")
        relocate("com.electronwill.nightconfig.", "com.electronwill.nightconfig_3_6_7.")
        relocate("org.apache.commons.pool2.", "org.apache.commons.pool2_2_11_1.")
        relocate("org.yaml.snakeyaml.", "org.yaml.snakeyaml_2_0.")
    }
}

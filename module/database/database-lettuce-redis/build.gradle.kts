import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

// 文档参考: https://www.cnblogs.com/throwable/p/11601538.html
// LettuceGithub： https://github.com/lettuce-io/lettuce-core

dependencies {
    compileOnlyApi("io.lettuce:lettuce-core:7.2.1.RELEASE")
    compileOnly("org.apache.commons:commons-pool2:2.12.1")

    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":module:basic:basic-configuration"))

    testImplementation("io.lettuce:lettuce-core:7.2.1.RELEASE")
    testImplementation("org.apache.commons:commons-pool2:2.12.1")
    testImplementation(rootProject.project(":common:common-core").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-legacy-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":common:common-platform-api").sourceSets["main"].output)
    testImplementation(rootProject.project(":module:basic:basic-configuration").sourceSets["main"].output)
    testImplementation(rootProject.project(":module:database:database-alkaid-redis").sourceSets["test"].output)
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
        ":module:database:database-alkaid-redis:testClasses",
    )
}

tasks {
    withType<ShadowJar> {
        relocate("io.netty.", "io.netty_4_2_5_final.")
        relocate("org.apache.commons.pool2.", "org.apache.commons.pool2_2_12_1.")
        relocate("reactor.", "reactor_3_6_6.")
        relocate("org.reactivestreams.", "org.reactivestreams_1_0_4.")
        relocate("org.slf4j.", "org.slf4j_1_7_36.")
        relocate("redis.clients.authentication.", "redis.clients.authentication_0_1_1_beta2.")
    }
}
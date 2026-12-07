dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":module:minecraft:minecraft-chat"))
    compileOnly(project(":module:minecraft:minecraft-i18n"))
    testImplementation(project(":common:common-core"))
    testImplementation(project(":common:common-util"))
    testImplementation(project(":common:common-platform-api"))
}

tasks.withType<Test> {
    dependsOn(
        project(":common:common-core").tasks.named("shadowJar"),
        project(":common:common-util").tasks.named("shadowJar"),
        project(":common:common-platform-api").tasks.named("shadowJar")
    )
}
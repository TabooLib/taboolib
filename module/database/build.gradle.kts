import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

dependencies {
    compileOnly("com.zaxxer:HikariCP:4.0.3")
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":module:basic:basic-configuration"))
    testImplementation(project(":common:common-core"))
    testImplementation(project(":common:common-platform-api"))
    testImplementation(project(":common:common-util"))
    testImplementation(project(":module:basic:basic-configuration"))
    testImplementation("com.zaxxer:HikariCP:4.0.3")
    testImplementation("org.xerial:sqlite-jdbc:3.42.0.0")
}

tasks {
    withType<ShadowJar> {
        relocate("com.zaxxer.hikari.", "com.zaxxer.hikari_4_0_3.")
    }
}

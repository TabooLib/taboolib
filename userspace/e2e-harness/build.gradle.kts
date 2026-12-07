import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

val localMavenRepository = file("${System.getProperty("user.home")}/.m2/repository").toURI().toString().removeSuffix("/")
val localTabooLibVersion = "${project.version}-local-dev"

dependencies {
    compileOnly(project(":common:boot"))
    compileOnly(project(":common:common-core"))
    compileOnly(project(":platform:platform-bukkit-entry"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly("ink.ptms.core:v12104:12104:universal")
}

tasks {
    processResources {
        inputs.property("localMavenRepository", localMavenRepository)
        inputs.property("localTabooLibVersion", localTabooLibVersion)
        filesMatching("META-INF/taboolib/env.properties") {
            expand("localMavenRepository" to localMavenRepository)
        }
        filesMatching("META-INF/taboolib/manifest.properties") {
            expand("localTabooLibVersion" to localTabooLibVersion)
        }
    }

    val bootClasses = rootProject.project(":common:boot").sourceSets["main"].output
    val bukkitClasses = rootProject.project(":platform:platform-bukkit-entry").sourceSets["main"].output
    withType<ShadowJar> {
        archiveClassifier.set("")
        // 消费端插件按 6.5 共享底座规则重定位，覆盖根工程面向框架模块的 org.tabooproject -> taboolib.library 规则
        relocators.clear()
        relocate("taboolib.library.reflex.", "taboolib.deps.org.tabooproject.reflex.")
        relocate("org.tabooproject.", "taboolib.deps.org.tabooproject.")
        relocate("org.objectweb.asm9.", "taboolib.deps.org.objectweb.asm.")
        relocate("org.objectweb.asm.", "taboolib.deps.org.objectweb.asm.")
        relocate("kotlin.", "taboolib.deps.kotlin.")
        relocate("kotlinx.coroutines.", "taboolib.deps.kotlinx.coroutines.")
        dependsOn(":common:boot:classes", ":platform:platform-bukkit-entry:classes")
        from(bootClasses) {
            include("taboolib/boot/**")
        }
        from(bukkitClasses) {
            include("**/*.class")
        }
    }
}

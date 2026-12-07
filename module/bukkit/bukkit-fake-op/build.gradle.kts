import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar


dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":module:bukkit-nms"))
    compileOnly("ink.ptms.core:v260100:260100-minimize")
    compileOnly("ink.ptms.core:v11701:11701-minimize:universal")
    compileOnly("net.bytebuddy:byte-buddy:1.14.9")
}

tasks.withType<ShadowJar> {
    relocate("net.bytebuddy.", "net.bytebuddy_1_14_9.")
}
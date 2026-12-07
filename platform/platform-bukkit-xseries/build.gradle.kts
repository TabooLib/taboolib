dependencies {
    // 仅限 XItemStack
    compileOnly(project(":module:basic:basic-configuration"))
    compileOnly(project(":module:minecraft:minecraft-chat"))
    compileOnly("ink.ptms.core:v12110:12110:mapped")
    compileOnly("com.google.code.findbugs:jsr305:3.0.2")
    compileOnly("org.apache.logging.log4j:log4j-api:2.14.1")

    testImplementation("ink.ptms.core:v12110:12110:mapped")
}


dependencies {
    compileOnly("com.google.code.gson:gson:2.8.7")
    compileOnly("net.md-5:bungeecord-chat:1.21-R0.4")
    compileOnly("net.md-5:bungeecord-serializer:1.21-R0.4")
    compileOnly("net.kyori:adventure-platform-bukkit:4.4.1")
    compileOnly("net.kyori:adventure-text-serializer-plain:4.26.1")
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-legacy-api"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":common:common-util"))

    testImplementation("net.md-5:bungeecord-chat:1.21-R0.4")
    testImplementation("net.md-5:bungeecord-serializer:1.21-R0.4")
    testImplementation("net.kyori:adventure-platform-bukkit:4.4.1")
    testImplementation("net.kyori:adventure-text-serializer-plain:4.26.1")
    testImplementation(project(":common:common-core"))
    testImplementation(project(":common:common-legacy-api"))
    testImplementation(project(":common:common-platform-api"))
    testImplementation(project(":common:common-util"))
}
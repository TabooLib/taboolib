import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

val asmVersion: String by project

// Server-wide shared core: microkernel (taboolib.common.*) + runtime assembler (taboolib.loader.*) + ASM 9 engine (taboolib.loader.relocate.*).
// Bundles taboolib.boot.{Artifact,MavenRepository,ClassLoaderBridge,ClassLoaderRegistry,ClassLoaderRouter,Environment,PluginManifest} (excluding Launcher) so shared pools hold zero plugin ClassLoader references.
dependencies {
    api(project(":common:boot"))
    compileOnly("org.ow2.asm:asm:$asmVersion")
    compileOnly("org.ow2.asm:asm-commons:$asmVersion")

    testImplementation("org.ow2.asm:asm:$asmVersion")
    testImplementation("org.ow2.asm:asm-commons:$asmVersion")
}

tasks.withType<JavaCompile> {
    options.debugOptions.debugLevel = "lines,source"
}

tasks.named<Jar>("jar") {
    archiveClassifier.set("plain")
    manifest {
        attributes("Implementation-Version" to project.version.toString())
    }
}

tasks.withType<ShadowJar> {
    exclude("taboolib/boot/Launcher*.class")
    manifest {
        attributes("Implementation-Version" to project.version.toString())
    }
}

tasks.named<Test>("test") {
    systemProperty("taboolib.version", project.version.toString())
}

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

// Standalone plugin boot layer (pure JDK 8+, zero external deps, zero :common:common-core / ASM).
dependencies {
    testImplementation(project(":common:common-core"))
}

tasks.withType<JavaCompile> {
    options.debugOptions.debugLevel = "lines,source"
}

tasks.named<Jar>("jar") {
    archiveClassifier.set("plain")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    includeEmptyDirs = false
}

tasks.named<ShadowJar>("shadowJar") {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    includeEmptyDirs = false
    doLast {
        val size = archiveFile.get().asFile.length()
        require(size <= 50 * 1024) { ":common:boot jar exceeded 50 KB budget: $size bytes" }
    }
}

tasks.named<Test>("test") {
    dependsOn("shadowJar", ":common:common-core:shadowJar")
    systemProperty("taboolib.test.coreJar", project(":common:common-core").tasks.named("shadowJar").get().outputs.files.singleFile.absolutePath)
    systemProperty("taboolib.test.bootJar", tasks.named("shadowJar").get().outputs.files.singleFile.absolutePath)
}

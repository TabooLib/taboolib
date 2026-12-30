import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.io.File
import java.lang.reflect.Proxy
import java.net.URLClassLoader

plugins {
    `maven-publish`
    java
    id("org.jetbrains.kotlin.jvm") version "1.8.22" apply false
    id("com.github.johnrengelman.shadow") version "7.1.2" apply false
}

val reflexVersion: String by project

repositories {
    mavenLocal()
    maven("https://repo.tabooproject.org/repository/releases")
    maven("https://maven.aliyun.com/repository/central")
    mavenCentral()
}

val taboolibIndexTools by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    taboolibIndexTools("org.tabooproject.reflex:analyser:$reflexVersion")
}

val commitId = providers.exec {
    commandLine("git", "rev-parse", "--short=7", "HEAD")
}.standardOutput.asText.map { it.trim() }.get()

val buildId = providers.exec {
    commandLine("git", "rev-list", "--count", "HEAD")
}.standardOutput.asText.map { it.trim() }.get()

allprojects {
    version = "$version-$commitId"
}

subprojects {
    apply(plugin = "java-library")
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "com.github.johnrengelman.shadow")
    apply(plugin = "maven-publish")

    repositories {
        maven("https://jitpack.io")
        maven("https://libraries.minecraft.net")
        maven("https://repo1.maven.org/maven2")
        maven("https://maven.aliyun.com/repository/central")
        maven("https://repo.codemc.io/repository/nms/")
        maven("https://repo.tabooproject.org/repository/releases")
        mavenLocal()
        mavenCentral()
    }

    dependencies {
        compileOnly(kotlin("stdlib"))
        compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
        compileOnly("com.google.guava:guava:21.0")
        compileOnly("com.google.code.gson:gson:2.8.7")
        compileOnly("org.apache.commons:commons-lang3:3.5")
        compileOnly("org.tabooproject.reflex:reflex:$reflexVersion")
        compileOnly("org.tabooproject.reflex:analyser:$reflexVersion")
        // 测试依赖
        testImplementation(kotlin("stdlib"))
        testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
        testImplementation("com.google.guava:guava:21.0")
        testImplementation("com.google.code.gson:gson:2.8.7")
        testImplementation("org.apache.commons:commons-lang3:3.5")
        testImplementation("org.tabooproject.reflex:reflex:$reflexVersion")
        testImplementation("org.tabooproject.reflex:analyser:$reflexVersion")
        testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.8.1")
        testImplementation("org.junit.jupiter:junit-jupiter-api:5.8.1")
    }

    java {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
        withSourcesJar()
    }

    tasks.withType<Test> {
        useJUnitPlatform()
    }

    // Gradle 8.9：test 类路径消费依赖工程 shadowJar（classifier 为空）时须显式 dependsOn
    afterEvaluate {
        tasks.withType<Test>().configureEach {
            val shadowTasks = configurations.findByName("testImplementation")?.dependencies
                ?.filterIsInstance<org.gradle.api.artifacts.ProjectDependency>()
                ?.mapNotNull { dep ->
                    val depProject = dep.dependencyProject
                    depProject.tasks.findByName("shadowJar")?.let { depProject.tasks.named("shadowJar") }
                }
                ?: emptyList()
            if (shadowTasks.isNotEmpty()) {
                dependsOn(shadowTasks)
            }
        }
    }

    if (project.name.endsWith("-entry")) {
        tasks.named<Jar>("jar") { archiveClassifier.set("plain") }
    }

    tasks.withType<ShadowJar> {
        archiveClassifier.set("")
        manifest {
            attributes(
                "TabooLib-Build" to buildId,
                "TabooLib-Commit" to commitId,
            )
        }
        if (project.name != "boot" && project.name != "common-core") {
            relocate("org.tabooproject", "taboolib.library")
        }
    }

    tasks.build {
        dependsOn("shadowJar")
    }

    // 为所有框架模块在构建期产出 META-INF/taboolib/index（复用 Reflex analyser 的 ClassIndexWriter）
    if (project.name != "boot" && project.name != "common-core" && project.name != "verification" && !project.name.endsWith("-entry") && project.file("src/main").exists()) {
        val indexOutDir = layout.buildDirectory.dir("generated/taboolib-index")
        val generateTabooLibIndex = tasks.register("generateTabooLibIndex") {
            val javaCompile = tasks.named<JavaCompile>("compileJava")
            val kotlinCompile = tasks.named<KotlinCompile>("compileKotlin")
            dependsOn(javaCompile, kotlinCompile)
            inputs.files(javaCompile.map { it.destinationDirectory }, kotlinCompile.map { it.destinationDirectory })
            outputs.dir(indexOutDir)
            doLast {
                val outRoot = indexOutDir.get().asFile
                outRoot.deleteRecursively()
                val toolUrls = rootProject.configurations["taboolibIndexTools"].files
                    .map { it.toURI().toURL() }
                    .toTypedArray()
                URLClassLoader(toolUrls, null).use { cl ->
                    val writerCls = cl.loadClass("org.tabooproject.reflex.index.ClassIndexWriter")
                    val filterCls = cl.loadClass("org.tabooproject.reflex.index.ClassIndexWriter\$ClassFilter")
                    val entryCls = cl.loadClass("org.tabooproject.reflex.index.ClassIndex\$Entry")
                    val getClassName = entryCls.getMethod("getClassName")
                    val hasMetadata = entryCls.getMethod("hasMetadata")
                    val filterProxy = Proxy.newProxyInstance(cl, arrayOf(filterCls)) { _, method, args ->
                        if (method.name == "accept") {
                            val entry = args[0]
                            val clsName = getClassName.invoke(entry) as String
                            hasMetadata.invoke(entry) == true && !clsName.startsWith("taboolib.boot.") &&
                                ".library." !in clsName && ".libs." !in clsName &&
                                clsName.substringAfterLast('$', "").toIntOrNull() == null
                        } else {
                            false
                        }
                    }
                    val writer = writerCls.getConstructor(filterCls, Set::class.java, Set::class.java)
                        .newInstance(filterProxy, setOf("taboolib.deps.kotlin."), setOf("taboolib.deps.kotlin.jvm.internal.", "taboolib.deps.kotlin.coroutines.jvm.internal."))
                    val addDir = writerCls.getMethod("addDirectory", File::class.java)
                    val writeTo = writerCls.getMethod("writeTo", File::class.java)
                    val javaDir = javaCompile.get().destinationDirectory.get().asFile
                    val kotlinDir = kotlinCompile.get().destinationDirectory.get().asFile
                    if (javaDir.isDirectory) addDir.invoke(writer, javaDir)
                    if (kotlinDir.isDirectory) addDir.invoke(writer, kotlinDir)
                    writeTo.invoke(writer, File(outRoot, "META-INF/taboolib/index"))
                }
            }
        }
        sourceSets["main"].output.dir(mapOf("builtBy" to generateTabooLibIndex), indexOutDir)
    }

    tasks.withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-XDenableSunApiLintControl"))
    }

    tasks.withType<KotlinCompile> {
        kotlinOptions {
            jvmTarget = "1.8"
            freeCompilerArgs = listOf("-Xjvm-default=all")
        }
    }
}

subprojects
    .filter { it.name != "common" && it.name != "module" && it.name != "platform" && it.name != "userspace" && it.name != "expansion" && it.name != "e2e-harness" && it.name != "verification" && !it.name.startsWith("impl") }
    .forEach { proj ->
        proj.publishing { applyToSub(proj) }
    }

fun PublishingExtension.applyToSub(subProject: Project) {
    repositories {
        maven("https://repo.tabooproject.org/repository/releases") {
            credentials {
                username = project.findProperty("taboolibUsername").toString()
                password = project.findProperty("taboolibPassword").toString()
            }
            authentication {
                create<BasicAuthentication>("basic")
            }
        }
//        maven("http://repo.aeoliancloud.com/repository/releases") {
//            isAllowInsecureProtocol = true
//            credentials {
//                username = project.findProperty("aeolianUsername").toString()
//                password = project.findProperty("aeolianPassword").toString()
//            }
//            authentication {
//                create<BasicAuthentication>("basic")
//            }
//        }
        mavenLocal()
    }
    publications {
        create<MavenPublication>("maven") {
            // 构件名
            artifactId = if (subProject.ext.has("publishId")) subProject.ext.get("publishId").toString() else subProject.name
            // 组
            groupId = "io.izzel.taboolib"
            // 版本号
            version = when {
                project.hasProperty("devLocal") -> project.version.toString().let { "${it.substringBeforeLast('-')}-999999-dev-${it.substringAfterLast('-')}-local-dev" }
                project.hasProperty("dev") -> "${project.version}-dev"
                else -> "${project.version}"
            }
            // 构件
            artifact(subProject.tasks["kotlinSourcesJar"])
            artifact(subProject.tasks["shadowJar"])
            // 将 compileOnlyApi 声明的外部三方依赖写入 POM（不打进 shadowJar），保证消费者编译期自动传递
            pom.withXml {
                val exported = subProject.configurations.findByName("compileOnlyApi")
                    ?.dependencies
                    ?.filterIsInstance<org.gradle.api.artifacts.ExternalModuleDependency>()
                    .orEmpty()
                if (exported.isNotEmpty()) {
                    val depsNode = asNode().appendNode("dependencies")
                    exported.forEach { dep ->
                        val depNode = depsNode.appendNode("dependency")
                        depNode.appendNode("groupId", dep.group)
                        depNode.appendNode("artifactId", dep.name)
                        dep.version?.let { depNode.appendNode("version", it) }
                        depNode.appendNode("scope", "compile")
                    }
                }
            }
            println("> Apply \"$groupId:$artifactId:$version\"")
        }
    }
}

@file:Suppress("GradlePackageUpdate")

dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":common:common-util"))
    compileOnly("org.openjdk.nashorn:nashorn-core:15.4")
}
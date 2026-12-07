val asmVersion: String by project

dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    testImplementation(project(":common:common-core"))
    testImplementation(rootProject.project(":common:common-util").sourceSets["main"].output)
    testImplementation("org.ow2.asm:asm:$asmVersion")
    testImplementation("org.ow2.asm:asm-commons:$asmVersion")
}

dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly(project(":common:common-util"))
    compileOnly(project(":common:common-platform-api"))
    compileOnly(project(":module:basic:basic-configuration"))
    compileOnly(project(":module:database"))
    compileOnly(project(":module:database:database-ptc"))
    compileOnly(project(":platform:platform-bukkit"))
    // 服务端
    compileOnly("ink.ptms.core:v11701:11701-minimize:universal")
}

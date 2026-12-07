repositories {
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly(project(":common:common-core"))
    compileOnly("com.velocitypowered:velocity-api:3.1.1")
}

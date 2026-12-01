// Minigame framework. Shaded into each game plugin (one game per server, so no relocation needed).
plugins {
    id("nexus.java-conventions")
}

val libs = the<org.gradle.accessors.dm.LibrariesForLibs>()

dependencies {
    compileOnly(libs.paper.api)
    compileOnly(project(":platform:paper-core"))
    compileOnly(project(":platform:client"))
    compileOnly(project(":platform:protocol"))
    testImplementation(libs.paper.api)
    testImplementation(libs.mockbukkit)
    testImplementation(project(":platform:paper-core"))
}

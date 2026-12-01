// Minigame framework. Shaded into each game plugin (one game per server, so no relocation needed).
plugins {
    id("nexus.java-conventions")
}

val libs = the<org.gradle.accessors.dm.LibrariesForLibs>()

dependencies {
    // Paper provides Gson and Guava, and nexus-core provides the relocated protobuf runtime.
    implementation(libs.protobuf.java.util) { isTransitive = false }
    compileOnly(libs.paper.api)
    compileOnly(project(":platform:paper-core"))
    compileOnly(project(":platform:client"))
    compileOnly(project(":platform:protocol"))
    testImplementation(project(":platform:testing"))
}

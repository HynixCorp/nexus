// Shared test fixtures for Paper modules (MockBukkit 26.3 compatibility, fake NexusApi, game-session helpers).
// Consumed as testImplementation(project(":platform:testing")).
plugins {
    id("nexus.java-conventions")
}

val libs = the<org.gradle.accessors.dm.LibrariesForLibs>()

dependencies {
    api(libs.paper.api)
    api(libs.mockbukkit)
    api(platform(libs.junit.bom))
    api(libs.junit.jupiter)
    api(libs.assertj)
    api(libs.mockito)
    api(project(":platform:game-api"))
    api(project(":platform:paper-core"))
    api(project(":platform:client"))
    api(project(":platform:protocol"))
}

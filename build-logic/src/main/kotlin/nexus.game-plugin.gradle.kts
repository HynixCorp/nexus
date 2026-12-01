// Conventions for a minigame plugin: Paper plugin + nexus-core (runtime-provided) + game-api (shaded).
plugins {
    id("nexus.paper-plugin")
}

dependencies {
    compileOnly(project(":platform:paper-core"))
    compileOnly(project(":platform:client"))
    compileOnly(project(":platform:protocol"))
    implementation(project(":platform:game-api"))
    testImplementation(project(":platform:paper-core"))
    testImplementation(project(":platform:client"))
    testImplementation(project(":platform:protocol"))
}

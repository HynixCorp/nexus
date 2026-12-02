plugins {
    id("nexus.paper-plugin")
}

dependencies {
    compileOnly(project(":platform:paper-core"))
    compileOnly(project(":platform:client"))
    compileOnly(project(":platform:protocol"))
    testImplementation(project(":platform:paper-core"))
    testImplementation(project(":platform:client"))
    testImplementation(project(":platform:protocol"))
    testImplementation(project(":platform:testing"))
    testImplementation(project(":platform:game-api"))
}

tasks.shadowJar { archiveBaseName = "nexus-guard" }

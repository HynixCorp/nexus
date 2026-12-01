plugins {
    id("nexus.paper-plugin")
}

dependencies {
    compileOnly(project(":platform:paper-core"))
    compileOnly(project(":platform:client"))
    compileOnly(project(":platform:protocol"))
    testImplementation(project(":platform:paper-core"))
}

tasks.shadowJar { archiveBaseName = "nexus-lobby" }

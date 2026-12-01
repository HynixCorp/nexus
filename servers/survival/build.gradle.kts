// "NexusSurvival": installed on player-owned PERSISTENT servers (owner tools, sleep/wake UX, backups).
plugins {
    id("nexus.paper-plugin")
}

dependencies {
    compileOnly(project(":platform:paper-core"))
    compileOnly(project(":platform:client"))
    compileOnly(project(":platform:protocol"))
    compileOnly(libs.protobuf.java.util)
    testImplementation(project(":platform:paper-core"))
    testImplementation(project(":platform:client"))
    testImplementation(project(":platform:protocol"))
}

tasks.shadowJar { archiveBaseName = "nexus-survival" }

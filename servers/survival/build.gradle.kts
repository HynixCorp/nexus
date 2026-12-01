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

tasks.named<xyz.jpenilla.runpaper.task.RunServer>("runServer") {
    val devProperties = runDirectory.file("server.properties")
    doFirst {
        val file = devProperties.get().asFile
        if (!file.exists()) {
            file.parentFile.mkdirs()
            file.writeText("server-ip=127.0.0.1\nwhite-list=false\n")
        }
    }
    providers.systemProperty("nexus.owner").orNull?.let { systemProperty("nexus.owner", it) }
}

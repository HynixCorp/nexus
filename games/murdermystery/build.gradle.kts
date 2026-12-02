plugins {
    id("nexus.game-plugin")
}

dependencies {
    testImplementation(project(":platform:testing"))
}

tasks.shadowJar { archiveBaseName = "nexus-murdermystery" }

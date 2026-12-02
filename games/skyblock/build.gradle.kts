plugins {
    id("nexus.game-plugin")
}

dependencies {
    compileOnly(libs.gson)
    testImplementation(libs.gson)
    testImplementation(project(":platform:testing"))
}

tasks.shadowJar { archiveBaseName = "nexus-skyblock" }

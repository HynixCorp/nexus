// Conventions for the Velocity proxy plugin.
plugins {
    id("nexus.java-conventions")
    id("com.gradleup.shadow")
    id("xyz.jpenilla.run-velocity")
}

val libs = the<org.gradle.accessors.dm.LibrariesForLibs>()

dependencies {
    compileOnly(libs.velocity.api)
    annotationProcessor(libs.velocity.api)
    testImplementation(libs.velocity.api)
}

tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
    archiveClassifier = "all"
    filesMatching("META-INF/services/**") { duplicatesStrategy = DuplicatesStrategy.INCLUDE }
    mergeServiceFiles()
}

tasks.named("assemble") { dependsOn("shadowJar") }

tasks.named<xyz.jpenilla.runvelocity.task.RunVelocity>("runVelocity") {
    velocityVersion(libs.versions.velocity.get())
}

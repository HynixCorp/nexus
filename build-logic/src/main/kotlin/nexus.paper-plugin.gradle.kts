// Conventions for a deployable Paper plugin (paper-plugin.yml based).
// - compileOnly Paper API
// - shadowJar is the deployable artifact (build/libs/<name>-<version>-all.jar)
// - `processResources` expands ${version} in paper-plugin.yml
// - `runServer` boots a local Paper 26.3 dev server with this plugin (+ nexus-core when applied to a non-core plugin)
plugins {
    id("nexus.java-conventions")
    id("com.gradleup.shadow")
    id("xyz.jpenilla.run-paper")
}

val libs = the<org.gradle.accessors.dm.LibrariesForLibs>()

dependencies {
    compileOnly(libs.paper.api)
    testImplementation(libs.paper.api)
    testImplementation(libs.mockbukkit)
}

tasks.processResources {
    val props = mapOf("version" to project.version.toString())
    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching(listOf("paper-plugin.yml", "plugin.yml")) { expand(props) }
}

tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
    archiveClassifier = "all"
    // Paper 26.3 ships protobuf-java 4.29 on the server classpath and plugin classloaders are parent-first,
    // so our newer generated code would bind to the old runtime and fail its gencode/runtime check.
    // EVERY Paper plugin relocates protobuf to the single copy bundled in nexus-core: nexus-core rewrites and
    // bundles the runtime + generated classes; dependent plugins (compileOnly) only get their references rewritten
    // and resolve the classes from nexus-core via `join-classpath`.
    relocate("com.google.protobuf", "us.jcedeno.nexus.core.lib.protobuf")
    filesMatching("META-INF/services/**") { duplicatesStrategy = DuplicatesStrategy.INCLUDE }
    mergeServiceFiles()
}

tasks.named("assemble") { dependsOn("shadowJar") }

tasks.named<xyz.jpenilla.runpaper.task.RunServer>("runServer") {
    minecraftVersion(libs.versions.minecraft.get())
    jvmArgs("-Xms1G", "-Xmx2G", "-Dcom.mojang.eula.agree=true", "-Dnexus.dev=true")
    if (project.path != ":platform:paper-core") {
        pluginJars.from(project(":platform:paper-core").tasks.named("shadowJar"))
    }
}

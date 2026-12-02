// "nexus-core": installed on every Paper server in the network. Other plugins depend on it at runtime
// (paper-plugin.yml dependency) and compileOnly at build time; its libraries are shaded + relocated here once.
plugins {
    id("nexus.paper-plugin")
}

dependencies {
    api(project(":platform:client"))
    api(project(":platform:protocol"))
    implementation(libs.configurate.yaml)
    compileOnly(libs.gson)
    implementation(libs.caffeine)
    // MockBukkit fixture (PaperExtension) for integration tests of Bukkit-facing services.
    testImplementation(project(":platform:testing"))
}

tasks.shadowJar {
    archiveBaseName = "nexus-core"
    dependencies {
        // Paper provides Gson and Guava to plugins through the server classloader.
        exclude(dependency("com.google.code.gson:gson:.*"))
        exclude(dependency("com.google.guava:guava:.*"))
    }
    val base = "us.jcedeno.nexus.core.lib"
    relocate("io.nats", "$base.nats")
    relocate("org.spongepowered.configurate", "$base.configurate")
    relocate("com.github.benmanes.caffeine", "$base.caffeine")
    // NOTE: nexus client/protocol classes keep their package: dependent plugins (lobby, games) compile against
    // them and resolve them from nexus-core's classloader. com.google.protobuf is relocated for ALL Paper plugins
    // in the nexus.paper-plugin convention (Paper 26.3 bundles an older protobuf-java on the parent classpath).
}

// English catalogs in new modules join this check without registering them separately. The trees are
// rooted at each module's resources (not the repository root), so they never overlap build outputs such
// as the root pluginJars directory.
val languageCatalogs = files(rootProject.subprojects.map { it.projectDir.resolve("src/main/resources") })
    .asFileTree.matching { include("**/lang/*.yml") }
tasks.withType<Test>().configureEach {
    inputs.files(languageCatalogs).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("nexus.catalogs", languageCatalogs.files.sorted().joinToString(File.pathSeparator))
}
tasks.register<Test>("translationCoverage") {
    group = "verification"
    description = "Checks translation integrity and reports missing keys by module and locale."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    filter.includeTestsMatching("*.TranslationCoverageTest")
    testLogging.showStandardStreams = true
    outputs.upToDateWhen { false }
}

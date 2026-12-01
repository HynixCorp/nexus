// "nexus-core": installed on every Paper server in the network. Other plugins depend on it at runtime
// (paper-plugin.yml dependency) and compileOnly at build time; its libraries are shaded + relocated here once.
plugins {
    id("nexus.paper-plugin")
}

dependencies {
    api(project(":platform:client"))
    api(project(":platform:protocol"))
    implementation(libs.configurate.yaml)
    implementation(libs.protobuf.java.util)
    implementation(libs.caffeine)
}

tasks.shadowJar {
    archiveBaseName = "nexus-core"
    val base = "us.jcedeno.nexus.core.lib"
    relocate("io.nats", "$base.nats")
    relocate("org.spongepowered.configurate", "$base.configurate")
    relocate("com.github.benmanes.caffeine", "$base.caffeine")
    // NOTE: nexus client/protocol classes keep their package: dependent plugins (lobby, games) compile against
    // them and resolve them from nexus-core's classloader. com.google.protobuf is relocated for ALL Paper plugins
    // in the nexus.paper-plugin convention (Paper 26.3 bundles an older protobuf-java on the parent classpath).
}

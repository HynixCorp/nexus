plugins {
    id("nexus.velocity-plugin")
}

dependencies {
    implementation(project(":platform:client"))
    compileOnly("org.geysermc.floodgate:api:2.2.5-20260917.145236-21") { isTransitive = false }
    compileOnly("org.geysermc.cumulus:cumulus:1.1.2")
}

tasks.shadowJar {
    archiveBaseName = "nexus-proxy"
    val base = "us.jcedeno.nexus.proxy.lib"
    relocate("io.nats", "$base.nats")
    relocate("com.google.protobuf", "$base.protobuf")
}

tasks.test {
    inputs.property("natsTestServer", providers.environmentVariable("NEXUS_TEST_NATS_SERVER").orElse(""))
}

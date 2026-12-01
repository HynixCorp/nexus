plugins {
    id("nexus.velocity-plugin")
}

dependencies {
    implementation(project(":platform:client"))
}

tasks.shadowJar {
    archiveBaseName = "nexus-proxy"
    val base = "us.jcedeno.nexus.proxy.lib"
    relocate("io.nats", "$base.nats")
    relocate("com.google.protobuf", "$base.protobuf")
}

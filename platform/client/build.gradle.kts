// Pure Java clients shared by nexus-core (Paper) and the Velocity plugin. No Minecraft dependencies.
plugins {
    id("nexus.java-conventions")
}

dependencies {
    api(project(":platform:protocol"))
    api(libs.jnats)
    implementation(libs.protobuf.java.util)
}

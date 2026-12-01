// Headless Minecraft client harness for end-to-end game verification (see docs/testing-e2e.md).
plugins {
    id("nexus.java-conventions")
    application
}

// The root build restricts project repositories. Resolve this tool-only classpath
// separately so OpenCollab does not participate in resolving production plugins.
buildscript {
    repositories {
        mavenCentral()
        maven("https://repo.opencollab.dev/maven-releases/") {
            content {
                includeGroupByRegex("org\\.geysermc.*")
                includeGroupByRegex("org\\.cloudburstmc.*")
                includeGroupByRegex("com\\.nukkitx.*")
            }
        }
    }
}

val botProtocol = buildscript.configurations.detachedConfiguration(
    dependencies.create("org.geysermc.mcprotocollib:protocol:26.3-4"),
    dependencies.create("net.kyori:adventure-text-serializer-plain:5.2.0"),
    dependencies.create("org.slf4j:slf4j-simple:2.0.17")
)

dependencies {
    implementation(files(botProtocol))
}

application {
    mainClass = "us.jcedeno.nexus.bots.Main"
    applicationDefaultJvmArgs = listOf("-XX:ActiveProcessorCount=2", "-Xmx384m")
}

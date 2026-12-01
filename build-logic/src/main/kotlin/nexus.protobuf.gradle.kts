// Applies the protobuf Gradle plugin and points it at the repository-wide /proto directory.
plugins {
    id("nexus.java-conventions")
    id("com.google.protobuf")
}

val libs = the<org.gradle.accessors.dm.LibrariesForLibs>()

dependencies {
    api(libs.protobuf.java)
}

sourceSets.named("main") {
    extensions.getByName<SourceDirectorySet>("proto").srcDir(rootProject.layout.projectDirectory.dir("proto"))
}

protobuf {
    protoc { artifact = libs.protoc.get().toString() }
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.removeIf { it.startsWith("-Xlint") }
}

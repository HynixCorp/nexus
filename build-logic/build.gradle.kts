plugins {
    `kotlin-dsl`
}

dependencies {
    // Expose the generated `libs` version-catalog accessors to precompiled script plugins.
    implementation(files(libs.javaClass.superclass.protectionDomain.codeSource.location))
    implementation(libs.gradle.shadow)
    implementation(libs.gradle.protobuf)
    implementation(libs.gradle.run.task)
}

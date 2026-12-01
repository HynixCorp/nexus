// Root project: aggregate tasks only. Module configuration lives in build-logic convention plugins.
tasks.register("pluginJars") {
    group = "nexus"
    description = "Builds every deployable plugin jar into build/plugins/."
    val deployables = listOf(
        ":platform:paper-core", ":proxy:velocity", ":lobby", ":servers:survival",
        ":games:uhc", ":games:meetup", ":games:hungergames", ":games:skywars", ":games:fightclub",
    )
    dependsOn(deployables.map { "$it:shadowJar" })
    doLast {
        val out = layout.buildDirectory.dir("plugins").get().asFile
        out.mkdirs()
        deployables.forEach { path ->
            project(path).layout.buildDirectory.dir("libs").get().asFile
                .listFiles { f -> f.name.endsWith("-all.jar") }
                ?.forEach { it.copyTo(out.resolve(it.name.replace("-all", "")), overwrite = true) }
        }
    }
}

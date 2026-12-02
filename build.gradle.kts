// Root project: aggregate tasks only. Module configuration lives in build-logic convention plugins.
val deployablePlugins = listOf(
    ":platform:paper-core", ":proxy:velocity", ":lobby", ":servers:survival",
    ":games:uhc", ":games:meetup", ":games:hungergames", ":games:skywars", ":games:fightclub",
    ":games:bedwars", ":games:duels", ":games:bridge", ":games:buildbattle", ":games:murdermystery", ":games:tntgames", ":games:arcade", ":games:skyblock", ":games:prison", ":games:lifesteal", ":games:kitpvp", ":games:walls", ":games:ctw", ":games:races", ":games:pillars", ":games:woolbattle", ":games:defusal", ":features:guard", ":features:cosmetics",
)

// Sync keeps build/plugins/ to exactly one jar per plugin, which the runtime images require.
// Inputs are the shadowJar task outputs, so the task carries its own dependencies and its
// execution needs no Project reference (configuration-cache safe).
tasks.register<Sync>("pluginJars") {
    group = "nexus"
    description = "Builds every deployable plugin jar into build/plugins/."
    deployablePlugins.forEach { path -> from(project(path).tasks.named("shadowJar")) }
    into(layout.buildDirectory.dir("plugins"))
    // nexus-core-<version>-all.jar -> nexus-core-<version>.jar
    rename("""(.+)-all\.jar""", "$1.jar")
    // The images run as UID 1000. Do not inherit a restrictive umask from the build host.
    filePermissions { unix("rw-r--r--") }
    dirPermissions { unix("rwxr-xr-x") }
}

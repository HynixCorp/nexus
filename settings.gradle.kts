rootProject.name = "nexus"

pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/") { name = "papermc" }
        maven("https://repo.opencollab.dev/main/") {
            name = "opencollab"
            content { includeGroupByRegex("org\\.geysermc(\\..*)?") }
        }
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// ---- Shared platform libraries -------------------------------------------------
include(":platform:protocol")   // Generated protobuf messages (contract with Go services)
include(":platform:client")     // Pure-Java control-plane / agent / NATS clients (no Minecraft deps)
include(":platform:paper-core") // "nexus-core" Paper plugin: GUIs, sidebar, commands, i18n, agent bridge
include(":platform:game-api")   // Minigame framework (shaded into each game plugin)
include(":platform:testing")    // Shared test fixtures (MockBukkit 26.3 compat, fakes)

// ---- Edge ----------------------------------------------------------------------
include(":proxy:velocity")      // Velocity plugin: dynamic registry, host routing, wake-on-join

// ---- Servers -------------------------------------------------------------------
include(":lobby")
include(":servers:survival")   // Owner tools for player-hosted persistent servers
include(":games:uhc")
include(":games:meetup")
include(":games:hungergames")
include(":games:skywars")
include(":games:fightclub")
include(":games:bedwars")
include(":games:duels")
include(":games:bridge")
include(":games:buildbattle")
include(":games:murdermystery")
include(":games:tntgames")
include(":games:arcade")
include(":games:skyblock")
include(":games:prison")
include(":games:lifesteal")
include(":games:kitpvp")
include(":games:walls")
include(":games:ctw")
include(":games:races")
include(":games:pillars")
include(":games:woolbattle")
include(":games:defusal")
include(":features:guard")      // "nexus-guard" Paper plugin: server-side anti-cheat checks
include(":features:cosmetics")  // "nexus-cosmetics" Paper plugin: equipped cosmetics and wardrobe

// ---- Tooling -------------------------------------------------------------------
include(":tools:bots")          // Headless client harness for end-to-end game tests

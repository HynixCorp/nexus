"""Stage positions for clients without falling or boat physics. The plugin still validates every gate."""

# Fixtures teleport clients through shortened courses far faster than a player can move, so the
# per-mode personal-best floors are lowered to 1 ms here.
SETTINGS = {
    "races-dropper": {"dropper.shafts": 2, "dropper.minimum-best-ms": 1},
    "races-deathrun": {"seed": 17, "deathrun.sections": 1, "deathrun.rounds": 2, "deathrun.intermission-seconds": 2,
                       "deathrun.minimum-best-ms": 1},
    "races-parkour": {"seed": 17, "parkour.sections": 3, "parkour.minimum-best-ms": 1},
    "races-boat": {"boat.laps": 2, "boat.minimum-best-ms": 1},
}


def overrides(name, count):
    return {"game.mode": name.split("-", 1)[1], "game.min-players": str(count),
            "game.countdown-seconds": "2"}


def place(bot, xyz):
    return f"minecraft:execute at {bot} run minecraft:teleport {bot} {xyz}"


def place_boat(bot, xyz):
    return f"minecraft:execute as {bot} on vehicle at @s run minecraft:teleport @s {xyz}"


FIRST, SECOND = "NexusBot01", "NexusBot02"
_STAGES = {
    "races-dropper": {
        "dropper-miss": place(FIRST, "-3.5 102 -3.5"),
        "dropper-first-water": place(FIRST, "0.5 65.5 0.5"),
        "dropper-first-finish": place(FIRST, "16.5 65.5 0.5"),
        "dropper-second-water": place(SECOND, "0.5 65.5 0.5"),
        "dropper-second-finish": place(SECOND, "16.5 65.5 0.5"),
    },
    "races-deathrun": {
        "deathrun-first-runner": "minecraft:execute as @a[gamemode=adventure] at @s if entity @s[x=0,y=81,z=0,distance=..4] run minecraft:teleport @s 0.5 81 12.5",
        "deathrun-second-trapper": "minecraft:execute as @a[gamemode=adventure] at @s if entity @s[x=7,y=81,z=0,distance=..3] run minecraft:teleport @s 7.5 81 6.5 90 0",
        "deathrun-second-runner": "minecraft:execute as @a[gamemode=adventure] at @s if entity @s[x=0,y=81,z=0,distance=..4] run minecraft:teleport @s 0.5 81 12.5",
    },
    "races-parkour": {
        "parkour-first-checkpoint": place(FIRST, "0.5 81 20.5"),
        "parkour-fall": place(FIRST, "0.5 75 22.5"),
        "parkour-wind": place(FIRST, "-0.5 81 28.5"),
        "parkour-second-checkpoint": place(FIRST, "0.5 81 40.5"),
        "parkour-finish": place(FIRST, "0.5 81 60.5"),
    },
    "races-boat": {"boat-item": place_boat(FIRST, "6.5 81 0.5")},
}
for lane, bot in ((1, FIRST), (2, SECOND)):
    for lap in (1, 2):
        for gate, xyz in enumerate(("15.5 81 11.5", "0.5 81 25.5", "-15.5 81 11.5", "-3.5 81 0.5"), start=1):
            _STAGES["races-boat"][f"boat-{lane}-{lap}-{gate}"] = place_boat(bot, xyz)


def stage(name, log, console, handled):
    for request, command in _STAGES[name].items():
        if request in handled or f"E2E fixture {request}\n" not in log:
            continue
        handled.add(request)
        console.write(command + "\n")
        console.flush()

"""Stage Breakwater Depot approaches while leaving combat and objectives to the clients."""

SETTINGS = {
    "wins-needed": 2,
    "halftime-rounds": 1,
    "buy-seconds": 6,
    "round-seconds": 35,
    "fuse-seconds": 20,
    "kit-defuse-seconds": 2,
    "intermission-seconds": 2,
}

OVERRIDES = {"game.mode": "classic", "teams.size": "1", "game.countdown-seconds": "2"}

_STAGES = {
    "defusal-plant": (
        "minecraft:execute at NexusBot01 run minecraft:tp NexusBot01 11.5 81 -12.5 -90 0",
    ),
    "defusal-defuse": (
        "minecraft:execute at NexusBot01 run minecraft:tp NexusBot02 11.5 81 -12.5 90 0",
    ),
    "defusal-duel": (
        "minecraft:execute at NexusBot02 run minecraft:tp NexusBot02 -12.5 81 0.5 -90 0",
        "minecraft:execute at NexusBot02 run minecraft:tp NexusBot01 -7.5 81 0.5 90 0",
    ),
}


def stage(log, console, handled):
    for request, commands in _STAGES.items():
        if request in handled or f"E2E fixture {request}\n" not in log:
            continue
        handled.add(request)
        console.write("\n".join((*commands, f"minecraft:say E2E fixture {request} ready")) + "\n")
        console.flush()

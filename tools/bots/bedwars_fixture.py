"""Stage the Bed Wars fixture without replacing purchases, damage or bed-break handlers."""

SETTINGS = {"mutator": "wind-rush", "respawn-seconds": 3, "respawn-protection-seconds": 0}

OVERRIDES = {"game.mode": "doubles", "teams.size": "2", "game.countdown-seconds": "4"}

# Red and Blue are the first two islands in the default procedural arena. The bots
# establish their own teams before starting, so these coordinates are deterministic.
_STAGES = {
    "bedwars-forge": ("minecraft:execute at NexusBot01 run minecraft:tp NexusBot01 60.5 81 0.5",),
    "bedwars-shop": ("minecraft:execute at NexusBot01 run minecraft:tp NexusBot01 53.5 81 -3.5",),
    "bedwars-bed": ("minecraft:execute at NexusBot01 run minecraft:tp NexusBot01 34.5 81 36.5 0 25",),
    "bedwars-duel-one": (
        "minecraft:execute at NexusBot01 run minecraft:tp NexusBot01 -1.5 81 0.5",
        "minecraft:execute at NexusBot03 run minecraft:tp NexusBot03 0.5 81 0.5",
    ),
    "bedwars-duel-two": (
        "minecraft:execute at NexusBot01 run minecraft:tp NexusBot01 -1.5 81 0.5",
        "minecraft:execute at NexusBot04 run minecraft:tp NexusBot04 0.5 81 0.5",
    ),
    "bedwars-void-one": ("minecraft:execute at NexusBot03 run minecraft:tp NexusBot03 0.5 45 0.5",),
    "bedwars-void-two": ("minecraft:execute at NexusBot04 run minecraft:tp NexusBot04 0.5 45 0.5",),
}


def stage_reports(log, console, handled):
    """Run predeclared scene changes once after a client requests them."""
    for request, commands in _STAGES.items():
        if request in handled or f"E2E fixture {request}\n" not in log:
            continue
        handled.add(request)
        console.write("\n".join((*commands, f"minecraft:say E2E fixture {request} ready")) + "\n")
        console.flush()

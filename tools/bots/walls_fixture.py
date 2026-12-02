"""Stage two clients for real player melee and digging in a short hosted Classes match."""

SETTINGS = {"prep-seconds": 5, "border-seconds": 360, "arena-radius": 24}
OVERRIDES = {"game.mode": "classes", "game.countdown-seconds": "2", "game.min-players": "2"}

_STAGES = {
    "walls-prep": (
        "minecraft:execute at NexusBot01 if block 0 70 3 minecraft:reinforced_deepslate"
        " if block 12 60 12 minecraft:trial_spawner if block -12 60 12 minecraft:trial_spawner"
        " if block 12 60 -12 minecraft:trial_spawner if block -12 60 -12 minecraft:trial_spawner"
        " run minecraft:say Four trials sealed behind the divider",
    ),
    "walls-duel": (
        "minecraft:execute at NexusBot01 if block 0 70 3 minecraft:air run minecraft:say Divider cleared",
        "minecraft:execute at NexusBot01 run minecraft:tp NexusBot02 2.5 69 2.5",
        "minecraft:execute at NexusBot01 run minecraft:tp NexusBot01 1.0 69 2.5",
        "minecraft:attribute NexusBot01 minecraft:attack_damage base set 80",
    ),
    "walls-core": (
        "minecraft:execute at NexusBot01 run minecraft:tp NexusBot01 -15.5 69 14.5 0 30",
        "minecraft:execute at NexusBot01 if block -16 69 16 minecraft:ochre_froglight run minecraft:say Tide core reached",
    ),
    "walls-finish": (
        "minecraft:execute at NexusBot01 run minecraft:tp NexusBot02 2.5 69 2.5",
        "minecraft:execute at NexusBot01 run minecraft:tp NexusBot01 1.0 69 2.5",
    ),
}


def stage(log, console, handled):
    for key, commands in _STAGES.items():
        if key not in handled and f"E2E fixture {key}\n" in log:
            handled.add(key)
            console.write("\n".join((*commands, f"minecraft:say E2E {key} ready")) + "\n")
            console.flush()

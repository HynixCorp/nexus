"""Modern variants of the five classic game fixtures."""

MODES = {
    "uhc-modern": ("uhc", "modern", {}),
    "meetup-modern": ("meetup", "modern", {"voting": False}),
    "hungergames-modern": ("hungergames", "modern", {
        "modern.supply-interval-seconds": 1, "modern.supply-height": 5,
        "deathmatch-players": 2, "deathmatch-seconds": 12,
    }),
    "skywars-insane": ("skywars", "insane", {}),
    "skywars-vault": ("skywars", "vault", {}),
    "skywars-elytra": ("skywars", "elytra-start", {}),
    "fightclub-modern": ("fightclub", "modern", {}),
}

MIN_BOTS = {"hungergames-modern": 4, "skywars-vault": 3, "fightclub-modern": 4}

_CHECKS = {
    "uhc-modern": {
        "modern-starter": (
            "minecraft:execute if items entity NexusBot01 hotbar.* minecraft:crafter run minecraft:say Crafter ready",
            "minecraft:give NexusBot01 minecraft:ender_pearl",
        ),
        "modern-wind": (
            "minecraft:execute if items entity NexusBot01 hotbar.* minecraft:wind_charge run minecraft:say Wind charge ready",
        ),
    },
    "meetup-modern": {
        "modern-crossbow": (
            "minecraft:execute if items entity NexusBot01 hotbar.1 minecraft:crossbow run minecraft:say Crossbow ready",
        ),
    },
    "hungergames-modern": {
        "modern-drop": (
            "minecraft:execute at NexusBot01 if block 12 69 0 minecraft:chest run minecraft:say Supply chest landed",
        ),
        "modern-finale": (
            "minecraft:execute if items entity NexusBot01 hotbar.0 minecraft:mace run minecraft:say Deathmatch mace ready",
        ),
    },
    "skywars-vault": {
        "modern-vault": (
            "minecraft:execute at NexusBot01 if block 4 81 4 minecraft:vault run minecraft:say Mid vault ready",
        ),
        "modern-vault-kill": (
            "minecraft:damage NexusBot02 100 minecraft:player_attack by NexusBot01",
        ),
        "modern-vault-finale": (
            "minecraft:execute at NexusBot01 run minecraft:tp @a[gamemode=survival,name=!NexusBot01] 1.5 81 0.5",
            "minecraft:execute at NexusBot01 run minecraft:tp NexusBot01 -0.5 81 0.5",
            "minecraft:execute if items entity NexusBot01 hotbar.* minecraft:trial_key run minecraft:say Trial key in inventory",
        ),
    },
    "skywars-elytra": {
        "modern-wings": (
            "minecraft:execute if items entity NexusBot01 armor.chest minecraft:elytra run minecraft:say Elytra equipped",
        ),
    },
    "fightclub-modern": {
        "modern-axe": (
            "minecraft:execute if items entity NexusBot01 weapon.mainhand minecraft:iron_axe "
            "if items entity NexusBot01 weapon.offhand minecraft:shield run minecraft:say Axe and shield ready",
        ),
        "modern-mace": (
            "minecraft:execute as @a[gamemode=!spectator] if items entity @s weapon.mainhand minecraft:mace "
            "run minecraft:say Mace ready",
        ),
    },
}


def register(settings, minimums):
    for scenario, (game, _, overrides) in MODES.items():
        settings[scenario] = {**settings[game], **overrides}
    minimums.update(MIN_BOTS)


def stage(name, log, console, handled):
    for request, commands in _CHECKS.get(name, {}).items():
        if request in handled or f"E2E fixture {request}\n" not in log:
            continue
        handled.add(request)
        console.write("\n".join(commands) + "\n")
        console.flush()

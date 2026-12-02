"""Deterministic Arcade fixtures. Tile selection follows the live color call."""

import re

SETTINGS = {
    "arcade-blockparty": {"seed": 17, "blockparty.radius": 8,
                          "blockparty.colors": "red_concrete,blue_concrete", "blockparty.tile-width": 1},
    "arcade-mixed": {"seed": 17, "blockparty.radius": 8,
                    "blockparty.colors": "red_concrete,blue_concrete", "blockparty.tile-width": 1,
                    "rotation": "blockparty,prophunt", "intermission-seconds": 2,
                    "prophunt.hide-seconds": 3, "prophunt.hunt-seconds": 6},
}


def configure(mode, count):
    return {"game.mode": mode.removeprefix("arcade-"), "game.min-players": str(count),
            "game.countdown-seconds": "3", "arcade.blockparty.initial-ticks": "160"}


def stage_tiles(console, journal, players):
    match = re.search(r"Find (?:block\.minecraft\.)?(red_concrete|blue_concrete|Red Concrete|Blue Concrete)!", journal)
    if match is None:
        raise RuntimeError("Arcade fixture could not read the first color call")
    safe = match[1].lower().replace(" ", "_")
    unsafe = "blue_concrete" if safe == "red_concrete" else "red_concrete"
    # A shuffled two-color bag puts exactly one tile of each color in these two cells.
    # All movement happens before the native floor drop, and the fixture never edits the floor.
    for z in (-8, -7):
        for player in players:
            color = safe if player == players[0] else unsafe
            console.write(f"minecraft:execute at {player} if block -8 80 {z} minecraft:{color} "
                          f"run minecraft:tp {player} -7.5 81 {z + 0.5}\n")
    console.flush()

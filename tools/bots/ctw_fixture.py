"""Stage travel only. Both objective interactions come from the real client's packets."""

_STAGES = {
    "ctw-room": "16.5 73 8.5",
    "ctw-monument": "-19.5 73 0.5",
}


def stage(log, console, handled):
    for marker, destination in _STAGES.items():
        if marker in handled or f"E2E fixture {marker}\n" not in log:
            continue
        handled.add(marker)
        console.write(f"minecraft:execute at NexusBot01 run minecraft:tp NexusBot01 {destination}\n"
                      f"minecraft:say E2E fixture {marker} ready\n")
        console.flush()

# Your first game in 30 minutes

Start in a fresh Nexus checkout with Java 25, Git and Python 3.9+ available. The time budget assumes Gradle and Paper dependencies are cached. This example creates a game called Ringfall.

## Minutes 0–5 · Generate

```sh
tools/scaffold/new-game ringfall
```

Open the generated module in `games/ringfall`. The plugin prepares a stone disc using game-api's per-tick arena builder. The waiting phase starts the countdown when the arena is ready and enough players have joined. During the round, the last survivor wins. A round with multiple survivors at timeout draws.

## Minutes 5–15 · Register and build

Review the printed diff. It connects the Gradle project and jar collector, Paper image, agent-managed plugin list, Helm template and solo fleet, host permission bundle and the bot runner. The fleet requests one warm spare when deployed. The host node is reserved for future host controls. In a shared checkout, coordinate these edits with their owners first. Apply the registrations before editing the generated sources.

```sh
tools/scaffold/new-game ringfall --apply
./gradlew :games:ringfall:build
```

The shaded jar appears in `games/ringfall/build/libs/`. The two MockBukkit tests drive actual ticks and inspect the reported match result after a fall and a draw.

## Minutes 15–30 · Play and change a rule

With the Minecraft server EULA accepted, run two real clients on a temporary loopback Paper server.

```sh
python3 tools/bots/local.py ringfall
```

Look for the start announcement, victory message and clean shutdown in `tools/bots/build/reports/e2e/ringfall/`. Change `arena.radius` in the game's `config.yml`, rerun the scenario and observe how far the players travel. Put new player-facing messages in `lang/en_US.yml`. Describe the rule in `docs/games/ringfall.md` and update its scenario when the player-visible behavior changes.

To verify a change to the generator itself, run its isolation test. It uses the current generator with a temporary copy of the committed repository, applies registrations twice, and builds and tests the generated module.

```sh
tools/scaffold/test
```

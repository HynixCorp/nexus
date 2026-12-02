# Test the change you made

Run commands from the repository root. Start at the layer that can observe the behavior your patch changes.

| Change | Focused check | Evidence to inspect |
| --- | --- | --- |
| Pure game rules | `./gradlew :games:bridge:test --tests '*BridgeRatingsTest'` | Inputs, boundaries and outcomes without a server. |
| Paper event or phase | `./gradlew :games:bridge:test --tests '*BridgeMatchTest'` | MockBukkit dispatches real listeners. MatchDriver advances the scheduler, FakeNexusApi captures results. |
| Go service or store | `(cd services && go test -v ./internal/moderation -run '^TestModerationStoreContracts$' -count=1)` | The memory contract always runs. The same suite creates and drops an isolated schema when the PostgreSQL test URL is set. |
| Cross-player behavior | Follow the [two-client tutorial](first-game.md) or use an [existing scenario](../testing-e2e.md). | Client messages, positions, inventories, disconnects and server shutdown. |
| Helm, operator, routing or persistence | Follow the [k3d lifecycle fixture](../testing-k8s-e2e.md) on a machine with spare Docker capacity. | Fleet backfill, identity and routing, and a snapshot receipt verified across hibernation and wake. |
| Local-network wiring | `scripts/dev config` | Compose resolves the contributor overlay and shared dependency definitions. Exercise readiness with the [local network](../getting-started.md#one-command-contributor-network) before shipping. |

For the PostgreSQL variant, set `NEXUS_TEST_POSTGRES_URL` in your shell to a disposable database DSN whose role can create schemas. The contributor stack exposes PostgreSQL on loopback port 5432, with database and role `nexus`. Its generated password lives in `deploy/local/run/compose/credentials.env`. Read the verbose output for the PostgreSQL subtest. A skipped database case gives coverage only for the memory store.

For another Java module, change the Gradle project and test class in the table. A module's `build` task also packages its jar. For Go, substitute the changed package or its subtree. Run the consumer checks too when you change a shared API. Record the exact package, backend, fixture and result in the PR, especially when a required service was unavailable.

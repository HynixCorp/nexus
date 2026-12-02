# Contributing to Nexus

Read [ARCHITECTURE.md](ARCHITECTURE.md) for component contracts and [AGENTS.md](AGENTS.md) for path ownership and shared checkout rules. Use Java 25, the checked-in Gradle wrapper, and Go 1.27. The [getting started guide](docs/getting-started.md) covers standalone Paper and the full k3d environment.

## Choose a starting point

- [Architecture tour](docs/contributing/architecture-tour.md) follows one player through the components.
- [One-command contributor network](docs/getting-started.md#one-command-contributor-network) starts the API, data services, proxy and two Paper servers.
- [Your first game in 30 minutes](docs/contributing/first-game.md) generates, registers, builds and plays a minimal game.
- [Focused testing guide](docs/contributing/testing.md) maps changed modules to checks.
- [Review expectations and issue labels](docs/contributing/review.md) explains what evidence to include.

## Repository map

| Area | Paths |
| --- | --- |
| Contracts | `proto/` contains the Connect API and NATS events. `services/api` contains Kubernetes types. Generated code is tracked under `services/gen` and `deploy/helm/nexus/crds`. |
| Java platform | `platform/protocol`, `platform/client`, `platform/paper-core`, `platform/game-api` |
| Gameplay | `lobby/` and the separate game modules under `games/` |
| Minecraft edge | `proxy/velocity` |
| Go services | Entrypoints under `services/cmd`, application packages under `services/internal`, Postgres migrations under `services/migrations` |
| Deployment | `deploy/helm`, `deploy/docker`, `deploy/local`, `deploy/ansible`, `deploy/terraform` |
| Build and operations | `build-logic`, `.github/workflows`, `docs/` |

Coordinate changes across directories with the relevant owners. Keep public API and CRD changes additive. Regenerate only the affected artifacts with `make proto` or `make crds` and include the generated changes in the contract update. Prefer a local implementation when a module can own it cleanly.

## Add a minigame in ten steps

1. Define modes, player counts, match phases, resource requirements and how a game ends.
2. Add `games/<name>` as a Gradle module using the Nexus game plugin conventions and include it in settings.
3. Set a stable artifact name and declare the nexus-core dependency in `paper-plugin.yml`.
4. Implement a game definition with game-api. Keep rules and state transitions testable without Paper.
5. Wire lobby protection, teams, spectators, maps and match results through existing platform hooks.
6. Put configuration defaults in YAML and player-facing MiniMessage strings in `lang/en_US.yml`. Move blocking work off the Paper thread and use the scheduler to apply results.
7. Test phase transitions, invalid settings, empty or full queues, and disconnect/rejoin behavior with JUnit and AssertJ. Run `./gradlew :games:<name>:build`.
8. Smoke-test with `./gradlew :games:<name>:runServer` and a matching Minecraft client.
9. Coordinate `pluginJars`, the Paper image's artifact list, Helm ServerTemplates and ServerFleets, and lobby/queue discovery for your stable game and mode IDs.
10. Document game rules and flags under `docs/games/`. Verify at least one round through Velocity including a queue assignment, game end and fleet backfill.

## Changes and verification

Build and test your module before sharing changes. Run `go build`, `go vet` and `go test` against the relevant Go packages. For deployment work, run `make chart-check` and render the changed overlays. Keep secrets, downloaded jars, worlds, build output, and run directories out of commits.

Use Conventional Commits with a meaningful scope, for example `feat(deploy): add development Helm values` or `fix(uhc): apply final border radius`. Stage only the paths you own in shared checkouts. Describe the change, the tests you ran, and any migration or deployment steps in the review.

## CI and releases

CI runs the Java and Go builds and tests, Go vet and lint, Buf compatibility checks against `main`, and the deployment checks. The image workflow assembles the plugin jars before building the Paper and Velocity images and publishes Linux amd64 and arm64 variants along with the Go service images. GHCR images include provenance and SBOM attestations.

A `vMAJOR.MINOR.PATCH` tag runs CI and publishes the corresponding images before packaging the Helm chart and its checksum as GitHub release assets. Pre-release suffixes produce a GitHub prerelease.

## License

Nexus is licensed under the [GNU Affero General Public License v3.0 only](LICENSE) (`AGPL-3.0-only`). Contributions are accepted under the same license: by opening a pull request you agree that your change is licensed as AGPL-3.0-only, and you confirm you have the right to submit it (sign off each commit with `git commit -s`, per the [Developer Certificate of Origin](https://developercertificate.org/)).

The AGPL's network clause (section 13) means anyone who runs a modified Nexus for players must offer those players the corresponding source. Nexus offers the source through the in-game `/source` command and the dashboard footer; keep that link pointing at your fork if you run one.

Minecraft is a trademark of Mojang Synergies AB. Nexus is not an official Minecraft product and is not approved by or associated with Mojang or Microsoft.

# Nexus

Queue for UHC with a party, host a custom match, or give friends a survival world with its own address. Nexus runs all three on one Minecraft Java network. A survival world keeps its hostname while it sleeps in object storage. On an eligible join, Velocity sends the player to a lobby while the world restores, then moves them into the game.

| Play or host | What the repository provides |
| --- | --- |
| Official games | Ultra Hardcore, UHC Meetup, Hunger Games, SkyWars and FightClub, with warm queues, party assignment and match stats. |
| Host a server | A lobby browser and creation menus, custom UHC sessions, and persistent survival with members, delegated admins and world settings. |
| Use the dashboard | Discover servers, manage hosting, view stats and leaderboards, sign in with a lobby link code or optional Microsoft login. Stripe checkout is configurable. |
| Operate a community | Network and server-scoped moderation, reports and staff tools. Client enforcement and credentials require deployment configuration. |

[Product and hosting plans](docs/product.md) · [Documentation by audience](docs/README.md)

## Architecture at a glance

Velocity accepts Minecraft connections and routes to private Paper backends. The Go control plane resolves hostnames, authorizes player actions and matches parties. The Kubernetes operator keeps fleets warm and retires worlds after verifying their final snapshot. Dedicated machines take the baseline load. An optional autoscaler buys compatible Vultr or Linode capacity when games no longer fit. [Component diagram](docs/architecture/components.md) · [Architecture contract](ARCHITECTURE.md) · [Worked cost example](docs/cost-model.md)

## Try it

Run each command from the repository root. Paper fixtures require acceptance of the Minecraft server EULA.

| Scope | Command | What to look for |
| --- | --- | --- |
| One plugin | `./gradlew :games:uhc:runServer` | Java 25 starts standalone Paper 26.3 with UHC and NexusCore. Join `localhost:25565` with a matching client. Type `stop` in the console to exit. |
| A two-player match | `python3 tools/bots/local.py fightclub` | Java 25 and Python 3.9+ run two offline clients through combat, a winner and recycle. Results appear under `tools/bots/build/reports/e2e/fightclub/`. |
| Local services | `make dev-up` | Docker Compose starts PostgreSQL, JetStream and MinIO on loopback. Supply a container-reachable kubeconfig with the Nexus CRDs to include the API. Use `make dev-down` to stop. |
| A local network | `make dev-k3d` | With Docker Buildx, k3d, Helm, kubectl, OpenSSL, Java 25 and Go 1.27, build the images, import them and launch a lobby. Join `play.localhost:25565`. |

For the full network, inspect state with `kubectl --kubeconfig deploy/local/run/kubeconfig -n nexus get pods,mcs,mcf`. The separate Kubernetes E2E fixture exercises world retirement/wake and fleet behavior. [Local setup and teardown](docs/getting-started.md) · [Bot scenarios and recorded results](docs/testing-e2e.md) · [Kubernetes lifecycle tests](docs/testing-k8s-e2e.md)

## Repository map

| Path | Start here for |
| --- | --- |
| [games](games/), [lobby](lobby/), [servers](servers/) | Paper gameplay and hosting controls |
| [platform](platform/), [proxy/velocity](proxy/velocity/) | Shared Java protocol, clients, plugin APIs, test support and edge routing |
| [proto](proto/), [services](services/) | Wire schemas, CRDs, controllers, API, storage and CLI |
| [web](web/) | Browser dashboard |
| [deploy](deploy/), [tests/e2e](tests/e2e/), [tools/bots](tools/bots/) | Shipping images and Helm, infrastructure, local clusters and multiplayer verification |

## Project status

The five game modules, lobby, survival hosting, dashboard and control-plane services have implementations in this tree. Deployment coverage varies by feature. The bot and Kubernetes guides record what was exercised and the failures observed in those runs. The roadmap calls for authored maps, cosmetics, anti-cheat integration and replays. [Roadmap](docs/ROADMAP.md) · [Platform review](docs/reviews/2026-12-01-platform-review.md)

Nexus succeeds the earlier UHC project. Contributors can [start a local network](docs/getting-started.md#one-command-contributor-network), [build a first game](docs/contributing/first-game.md) or [test a single change](docs/contributing/testing.md). [Original UHC project](https://github.com/InfinityZ25/uhc) · [Contributing](CONTRIBUTING.md) · [Working tree and ownership rules](AGENTS.md)

## License

[AGPL-3.0-only](LICENSE). Running a modified Nexus for players means offering them its source; see [Contributing](CONTRIBUTING.md#license). Not an official Minecraft product; not approved by or associated with Mojang or Microsoft.

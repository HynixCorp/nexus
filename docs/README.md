# Nexus documentation

Choose a guide by what you want to do. The [glossary](glossary.md) explains terms used across the lobby, dashboard and cluster.

## Players and match hosts

- Pick a game or a hosting plan in the [product overview](product.md). Use the [lobby guide](lobby.md) to browse games, queue with friends, host a match and get a dashboard sign-in code.
- Learn the rules for [UHC](games/uhc.md), [UHC Meetup](games/meetup.md), [Hunger Games](games/hungergames.md), [SkyWars](games/skywars.md) or [FightClub](games/fightclub.md).
- Find a server, check stats or manage a subscription in the [web dashboard](web.md).

## World owners and community staff

- Manage visibility, members, world rules, local bans and sleep from the [survival host guide](survival.md).
- Configure a hostname, verify a custom domain or check plan quotas in the [control-plane guide](controlplane.md). Follow an authorized player's path back to a sleeping world in the [hibernate and wake sequence](architecture/hibernate-wake.md).
- Handle reports, punishments and staff chat with [network moderation](moderation.md). For account access, see the [dashboard sign-in sequence](architecture/sign-in.md).

## Operators and SREs

- Size a network with the [cost model](cost-model.md) and [dedicated and burst topology](architecture/deployment.md). Provision the overlay, nodes, DNS and storage with the [infrastructure guide](infrastructure.md).
- Install or upgrade using the [deployment guide](deployment.md) and [Helm chart reference](../deploy/helm/nexus/README.md). Use the [operations runbooks](operations.md) for backups, recovery, capacity and upgrade incidents.
- Diagnose individual components with the [Velocity](proxy.md), [control-plane](controlplane.md), [operator](operator.md), [pod agent](agent.md) and [autoscaler](autoscaler.md) references.
- Follow a queue ticket through to player arrival in the [matchmaking sequence](architecture/matchmaking.md). For dashboard hosting and provider configuration, see [web deployment](web.md).

## Contributors

- Start with [local setup](getting-started.md), the [contribution guide](../CONTRIBUTING.md) and [shared checkout rules](../AGENTS.md). Read the [architecture contract](../ARCHITECTURE.md) and [component diagram](architecture/components.md) before changing an interface.
- Build on [NexusCore](../platform/paper-core/README.md), the [game API](../platform/game-api/README.md) and [test support](../platform/testing/README.md).
- Inspect the [Paper](../deploy/docker/paper-runtime/README.md), [Velocity](../deploy/docker/velocity/README.md) and [local MinIO](../deploy/local/minio/README.md) runtime images.
- Exercise real clients with [headless multiplayer scenarios](testing-e2e.md) or test controllers, storage and routing with [Kubernetes E2E](testing-k8s-e2e.md).
- Check the current [project status](STATUS.md). Consult the [roadmap](ROADMAP.md), [December 2026 platform review](reviews/2026-12-01-platform-review.md) and [security reporting policy](../SECURITY.md).

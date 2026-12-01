# Nexus

A cheap-to-run, Kubernetes-native Minecraft network: official minigames, player-owned worlds that sleep in S3
and wake when someone pings or joins them, and player-hosted custom games, all behind one Velocity edge.

- **Games:** UHC (flagship), UHC Meetup, Hunger Games, SkyWars, FightClub
- **Lobby:** server browser, create/manage your own servers, minigame queues
- **Platform:** control plane (Go), Kubernetes operator (CRDs), in-pod agent (S3 snapshots, hibernation),
  cloud-burst autoscaler (Vultr/Linode), wake-on-ping DNS routing, matchmaking, load balancing
- **Targets:** Minecraft/Paper 26.3, Velocity 4.3.1, Java 25, Go 1.27, k3s

Start with [`ARCHITECTURE.md`](ARCHITECTURE.md) and [`AGENTS.md`](AGENTS.md).

Successor to [InfinityZ25/uhc](https://github.com/InfinityZ25/uhc); UHC feature reference: noobstersmc/UHC-1.16.

## Quick start
```bash
./gradlew pluginJars                 # all plugin jars -> build/plugins
./gradlew :games:uhc:runServer       # local Paper 26.3 with nexus-core + UHC (standalone mode)
cd services && go build ./...        # Go services
make dev-up                          # local stack (Postgres, NATS, MinIO, control plane) — see deploy/local
```

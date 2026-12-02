# Getting started

Use Java 25 (Temurin) for Paper or Velocity development and Go 1.27 for services and the CLI. The repository ships the Gradle wrapper. [Component map](../ARCHITECTURE.md) · [Contribution guide](../CONTRIBUTING.md)

## One-command contributor network

From a checkout with Java 25, Go 1.27, Python 3.9+, Git, Make, OpenSSL and Docker Compose v2 with `--wait` support, run the following after accepting the Minecraft server EULA. The Paper agent writes the EULA acceptance in each disposable backend. Reserve capacity for two Paper JVMs, Velocity, the data services and a cold build.

```sh
make dev
```

The command builds just the runtime plugins needed for this network, starts the [shared Compose dependencies](../deploy/local/compose.yaml) and waits for the API, both Paper agents and the Minecraft listener. Join **localhost:25565** with Minecraft Java 26.3. Enter the lobby and queue for FightClub solo with a second player. Check the API at `http://localhost:8080/readyz`.

This stack runs the control plane in development mode with an in-memory Kubernetes catalog and an explicit local PostgreSQL DSN. NATS handles messaging and MinIO provides the local bucket. The catalog advertises one lobby and one game. Use the k3d fixture below for fleet controllers or snapshot lifecycle changes. Credentials are generated under `deploy/local/run/`; run the start command again to renew the one-day service tokens. The stack and `dev-up` share the `nexus-local` Compose project and its data volumes.

```sh
make dev-down
```

This stops the local Compose project and keeps its data volumes. On a shared Docker daemon, check who is using that project before starting or stopping it. To validate its configuration without starting services, run `scripts/dev config`.

For a consistent build toolchain, open the checkout with **Dev Containers: Reopen in Container**. The [devcontainer](../.devcontainer/Dockerfile) installs Temurin 25, Go 1.27.1, Node 24, pnpm, Buf, the Go protobuf and Connect plugins and controller-gen. Run the Compose network on the host. For a first code change, start with the [architecture tour](contributing/architecture-tour.md) or [game tutorial](contributing/first-game.md).

### Verification on December 2, 2026

The merged Compose configuration resolved all eight services. A native control-plane process reached readiness with the contributor catalog, PostgreSQL 17 and JetStream. A proxy credential listed both `dev-lobby` and `dev-fightclub` as Ready in that catalog. The scaffold also completed a two-client match on standalone Paper. The complete Compose network and devcontainer image still need a cold-start test on a Docker host with room for the builds and both Paper JVMs.

## Run a plugin

```sh
./gradlew :games:uhc:runServer
```

Accept the Minecraft server EULA before using the dev server. Connect a matching Minecraft client to `localhost:25565`. The task includes nexus-core and the selected game plugin. The process starts in standalone mode with sample or local platform behavior. Stop it with `stop` in the server console. Use `./gradlew :games:uhc:build` for a focused build and tests. Other Paper modules provide the same task, for example `:games:skywars:runServer` or `:lobby:runServer`.

```sh
./gradlew pluginJars
make cli-build
```

Plugin jars are in `build/plugins/` and the CLI is `services/bin/nexusctl`.

## Control plane and dependencies with Compose

Docker and Docker Compose are required. `make dev-up` creates local database and MinIO credentials under `deploy/local/run/compose`, starts Postgres, JetStream, MinIO and the bucket initialization job, and generates an Ed25519 key using local Go and runs the control plane from source in a Go container when a kubeconfig is supplied. Ports bind to loopback. The Compose broker is an unauthenticated development fixture. The k3d chart uses separate broker users and a per-world MinIO snapshot writer.

| Service | Host address |
| --- | --- |
| Connect API and health | `http://127.0.0.1:8080` |
| Control-plane metrics | `http://127.0.0.1:9090/metrics` |
| Postgres | `127.0.0.1:5432` |
| NATS | `nats://127.0.0.1:4222` |
| MinIO API and console | `http://127.0.0.1:9000`, `http://127.0.0.1:9001` |

To start the control plane, supply an API-reachable kubeconfig at `deploy/local/run/compose/kubeconfig`. It must contain or reference credentials available inside the container. A Kubernetes API bound to the host's loopback is unreachable from the Compose container. When using a host API exposed to Docker, set the kubeconfig's server to `host.docker.internal` and retain certificate verification with the appropriate TLS server name. The Kubernetes namespace is `nexus` and the four Nexus CRDs must be installed. Run `make dev-up` again after adding the kubeconfig. The k3d workflow below supplies Kubernetes and a working Minecraft edge.

```sh
docker compose --profile controlplane -f deploy/local/compose.yaml logs -f controlplane
make dev-down
```

Compose volumes survive a normal stop. Keep the local credentials as long as the corresponding volumes exist.

## Full local network with k3d

Install Docker with Buildx, k3d, Helm, kubectl, OpenSSL, Java and Go, then run:

```sh
make dev-k3d
export KUBECONFIG="$PWD/deploy/local/run/kubeconfig"
kubectl -n nexus get pods,svc,mcs,mcf
kubectl -n nexus port-forward svc/nexus-controlplane 8080:8080
```

The script builds the plugins and images, creates or starts `nexus-dev`, imports images, applies CRDs, starts Postgres, and installs the Helm dev values with JetStream and MinIO. It writes a dedicated kubeconfig and waits for the lobby. Connect a Java Edition client to `play.localhost:25565`. If your resolver omits `*.localhost`, add a local DNS or hosts entry for the specific name. Runtime Java and Docker need enough memory for the lobby plus each additional warm game pod. Enable more fleets by adding `enabled: true` under the corresponding `serverFleets` entries in an override and setting `NEXUS_DEV_VALUES=/path/to/values.yaml` when running `make dev-k3d`.

In another terminal at the repo root:

```sh
cli="$PWD/deploy/local/run/nexusctl"
export NEXUS_TOKEN="$("$cli" tokens mint -role admin -id local-dev -ttl 30m \
  -key deploy/local/run/jwt.pem)"
"$cli" templates list
"$cli" servers list -o json
"$cli" queues
```

Use `"$cli" servers create -template survival-vanilla -name 'Local Survival' -slug local-survival -visibility public` to exercise server boot. If the API requires a player for the selected template, pass `-actor` with that player's UUID. To exercise snapshot hibernation, play briefly on the server, run `"$cli" servers stop SERVER_ID`, wait for `Hibernated`, then use `"$cli" servers start SERVER_ID`. Stop the cluster with `k3d cluster stop nexus-dev` between sessions. `k3d cluster delete nexus-dev` removes the disposable cluster and its local PVC data.

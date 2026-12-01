# Kubernetes lifecycle E2E

Use Docker Desktop on Apple Silicon with at least 6 GiB of free host disk, Java 25, Go 1.27, k3d, Helm, kubectl, OpenSSL, curl, jq, Python 3 and `uuidgen`. The cluster runs one k3s server and one agent. Leave TCP 25565 free on loopback. Nexus accepts the Minecraft server EULA when the agent prepares the game pods.

From the repository root:

```sh
brew install k3d helm
tests/e2e/up.sh
tests/e2e/run.sh
tests/e2e/down.sh
```

If k3d fails because Docker's default bridge pools are full, choose a subnet unused by Docker, the host, and Kubernetes. Retry deployment with the images from the previous attempt.

```sh
NEXUS_E2E_SUBNET=10.126.42.0/24 tests/e2e/up.sh --reuse-images
```

The stack uses arm64 images built from the checkout, the Helm development values plus [E2E overrides](../tests/e2e/values-e2e.yaml), and the local Postgres manifest. It uses the Helm chart's authenticated NATS and MinIO settings. The lobby and FightClub fleets each keep one joinable Paper server warm. The survival template uses a 120-second idle deadline and disables periodic snapshots so the test can identify the final offline save.

The runner creates a player-owned server with a fresh slug. It sends that hostname in the Minecraft handshake to the loopback ServiceLB mapping. Local DNS overrides are unnecessary. For an independent lifecycle check via the control plane, run `NEXUS_E2E_WAKE=api tests/e2e/run.sh`. The default checks wake via Velocity status ping.

Each scenario prints PASS or FAIL. The runner attempts the fleet check even if survival fails, and exits nonzero for any failed assertion. Logs, Kubernetes diagnostics, phase events, resource samples, and MinIO receipts stay in ignored `tests/e2e/run/`. Teardown deletes the E2E k3d cluster with its local volumes, the run's tagged images, its BuildKit instance and its fixture credentials.

## Findings

### Gradle assembly fails with configuration caching

`./gradlew --no-daemon pluginJars` completed the jar tasks but exited 1 with `Task :pluginJars ... cannot serialize Gradle script object references`. The root task reads `project(path)` and `layout` from its `doLast` action. The E2E build uses `--no-configuration-cache`, which assembled the same jars successfully. Configure a Gradle `Copy` task with provider-backed jar inputs and the output directory during configuration so the execution action needs no Project references. [Aggregate task](../build.gradle.kts)

### Docker automatic bridge allocation can fail on a shared workstation

On this host, `k3d cluster create --config tests/e2e/k3d.yaml` failed during network preparation with `all predefined address pools have been fully subnetted`. Docker already had bridges in every subnet of its automatic pool. Choosing an unused subnet with `NEXUS_E2E_SUBNET` allowed k3d to create a new bridge and start the fixture. This is a Docker host constraint. The E2E script exposes the subnet override so a retry can reuse the built images.

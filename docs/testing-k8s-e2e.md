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

The stack uses arm64 images built from the checkout, the Helm development values plus [E2E overrides](../tests/e2e/values-e2e.yaml), and the local Postgres manifest. It uses the Helm chart's authenticated NATS and MinIO settings. The lobby and FightClub fleets each keep one joinable Paper server warm. The fixture seeds flat worlds to reduce startup memory. The survival template uses a 120-second idle deadline and disables periodic snapshots so the test can identify the final offline save.

The runner creates a player-owned server with a fresh slug. It sends that hostname in the Minecraft handshake to the loopback ServiceLB mapping. Local DNS overrides are unnecessary. For an independent lifecycle check via the control plane, run `NEXUS_E2E_WAKE=api tests/e2e/run.sh`. The default checks wake via Velocity status ping.

Each scenario prints PASS or FAIL. The runner attempts the fleet check even if survival fails, and exits nonzero for any failed assertion. Logs, Kubernetes diagnostics, phase events, resource samples, and MinIO receipts stay in ignored `tests/e2e/run/`. Teardown deletes the E2E k3d cluster with its local volumes, the run's tagged images, its BuildKit instance and its fixture credentials.

## Findings

### Gradle assembly fails with configuration caching

`./gradlew --no-daemon pluginJars` completed the jar tasks but exited 1 with `Task :pluginJars ... cannot serialize Gradle script object references`. The root task reads `project(path)` and `layout` from its `doLast` action. The E2E build uses `--no-configuration-cache`, which assembled the same jars successfully. Configure a Gradle `Copy` task with provider-backed jar inputs and the output directory during configuration so the execution action needs no Project references. [Aggregate task](../build.gradle.kts)

### Docker automatic bridge allocation can fail on a shared workstation

On this host, `k3d cluster create --config tests/e2e/k3d.yaml` failed during network preparation with `all predefined address pools have been fully subnetted`. Docker already had bridges in every subnet of its automatic pool. Choosing an unused subnet with `NEXUS_E2E_SUBNET` allowed k3d to create a new bridge and start the fixture. This is a Docker host constraint. The E2E script exposes the subnet override so a retry can reuse the built images.

### Helm 4 rejected the survival template option

With the base chart and development values, `helm upgrade --install` created several workloads but exited 1 with `ServerTemplate ... .spec.options[0].label: field not declared in schema`. The Go type and established CRD require `displayName`. The E2E values use that name for the Wake on player join option. Change the base chart to match and add a server-side dry-run chart check with the CRDs installed. [Chart values](../deploy/helm/nexus/values.yaml) · [ServerTemplate type](../services/api/v1alpha1/servertemplate_types.go)

### Root-owned private build artifacts prevent plugin loading

Run the jar aggregator with `umask 077` as used by the local bootstrap, then build the two runtime images from those artifacts. Inside the resulting pods, the Velocity plugin and the Paper plugins were owned by root with mode `0600`, while the images ran as UID 1000. Velocity reported `java.nio.file.AccessDeniedException: plugins/nexus-proxy.jar` and still passed its TCP readiness probe. The E2E bootstrap now applies a public umask only to jar assembly. Normalize plugin modes when copying them into the final images and add a runtime-user readability check to the image smoke tests. [Local bootstrap](../deploy/local/up.sh) · [Paper Dockerfile](../deploy/docker/paper-runtime/Dockerfile) · [Velocity Dockerfile](../deploy/docker/velocity/Dockerfile)

### Cold Paper startup exceeded the initial fixture budget

With the 768 MiB Paper fixture cap and normal terrain, the FightClub pod repeatedly died with `OOMKilled` and exit code 137 around spawn generation. The preflight proxy and MinIO pods also recorded `OOMKilled` during that run. The Kubernetes API subsequently returned TLS handshake timeouts. This occurred on a 7.75 GiB Docker Desktop VM shared with other projects. The fixture now uses flat worlds, 896 MiB warm Paper limits, two active processors and Serial GC on each JVM, and a 192 MiB Velocity heap. The first live run used the original values and the retry used the reduced-load fixture. For performance sizing, reproduce with the intended terrain generator and dedicated Docker memory. [World fixture](../tests/e2e/world.yaml) · [E2E values](../tests/e2e/values-e2e.yaml)

### Control plane initially exits while NATS starts

On cold Helm installs, the control plane logged `could not connect to NATS with the configured URL` and restarted while the broker image was being pulled. Velocity also logged `UnknownHostException: nexus-nats` before the headless Service acquired a ready endpoint. Both recovered after JetStream became available. A bounded retry around the initial control-plane broker connection would let the process report unready during dependency startup. [Control-plane startup](../services/cmd/controlplane/main.go#L87) · [NATS Service](../deploy/helm/nexus/templates/nats.yaml#L11)

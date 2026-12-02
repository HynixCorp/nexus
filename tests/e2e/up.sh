#!/usr/bin/env bash
set -euo pipefail
umask 077
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

require docker k3d kubectl helm go openssl java
[[ $# == 0 || ($# == 1 && "$1" == --reuse-images) ]] || die "Usage: up.sh [--reuse-images]"
cd "$root"
docker info >/dev/null
check_disk
mkdir -p "$artifacts"
if [[ ! -s "$state/tag" ]]; then
  if cluster_exists; then
    die "Cluster $cluster already exists without an E2E ownership record."
  fi
  mkdir -p "$state"
  printf 'e2e-%s\n' "$(openssl rand -hex 6)" >"$state/tag"
fi
load_state
started=$SECONDS
cluster_args=()
if [[ -n "${NEXUS_E2E_SUBNET:-}" ]]; then
  cluster_args+=(--subnet "$NEXUS_E2E_SUBNET")
fi
if cluster_exists; then require_cluster_owner; fi

exec > >(tee "$artifacts/up.log") 2>&1
trap 'result=$?; if (( result != 0 )); then diagnostics; fi' EXIT

# Disable any base chart fleet apart from the two tested here, including fleets
# added to the chart after this fixture was written.
helm template nexus deploy/helm/nexus --show-only templates/server-resources.yaml |
  awk 'BEGIN {print "serverFleets:"}
    /^kind: ServerFleet$/ {fleet=1; next}
    fleet && /^  name: / {
      if ($2 != "lobby" && $2 != "fightclub-solo") print "  " $2 ": {enabled: false}"
      fleet=0
    }' >"$state/fleets.yaml"

if [[ $# == 0 ]]; then
  wait_for_host
  git rev-parse HEAD >"$artifacts/build-head.txt"
  git status --short >"$artifacts/build-status.txt"
  (cd services && go build -p 2 -o "$state/nexusctl" ./cmd/nexusctl)
  ./gradlew --no-daemon --max-workers=2 --console=plain pluginJars :tools:bots:installDist

  # Scope the BuildKit container and its cache to this run.
  if ! docker buildx inspect "nexus-$tag" >/dev/null 2>&1; then
    printf '[worker.oci]\n  max-parallelism = 2\n' >"$state/buildkit.toml"
    docker buildx create --name "nexus-$tag" --driver docker-container \
      --driver-opt memory=2500m --driver-opt cpu-period=100000 --driver-opt cpu-quota=200000 \
      --buildkitd-config "$state/buildkit.toml" >/dev/null
  fi
fi
[[ -x "$state/nexusctl" ]] || die "Missing E2E CLI. Run up.sh without --reuse-images."
build_image() {
  wait_for_host
  docker buildx build --builder "nexus-$tag" --load --platform linux/arm64 "$@"
}
images=()
rebuilt=0
for component in "${components[@]}"; do
  image="nexus.local/nexus-$component:$tag"
  if [[ $# == 0 ]]; then
    # A rebuild reuses the run's tag. Remember the replaced image so down.sh can remove it.
    if previous=$(docker image inspect --format '{{.Id}}' "$image" 2>/dev/null); then
      printf '%s\n' "$previous" >>"$state/superseded-image-ids"
      rebuilt=1
    fi
    case "$component" in
      controlplane|operator)
        build_image -t "$image" -f deploy/docker/services/Dockerfile --build-arg "SERVICE=$component" . ;;
      paper)
        build_image -t "$image" -f deploy/docker/paper-runtime/Dockerfile . ;;
      velocity)
        build_image -t "$image" -f deploy/docker/velocity/Dockerfile . ;;
      minio)
        build_image -t "$image" deploy/local/minio ;;
    esac
  fi
  [[ "$(docker image inspect --format '{{.Os}}/{{.Architecture}}' "$image")" == linux/arm64 ]] ||
    die "Missing linux/arm64 image $image. Run up.sh without --reuse-images."
  images+=("$image")
done

if [[ $# == 0 ]]; then
  # The local image tags are loaded. Reclaim the dedicated builder cache before k3d unpacks them.
  docker buildx rm "nexus-$tag"
fi
wait_for_host
if cluster_exists; then
  k3d cluster start "$cluster" --wait --timeout 3m
else
  k3d cluster create --config "$e2e/k3d.yaml" --servers-memory "${node_memory}m" \
    --runtime-label "nexus.e2e.owner=$tag@server:0" \
    ${cluster_args[@]+"${cluster_args[@]}"} --wait --timeout 3m
fi
k3d kubeconfig get "$cluster" >"$KUBECONFIG.tmp"
mv "$KUBECONFIG.tmp" "$KUBECONFIG"
kubectl wait --for=condition=Ready node --all --timeout=120s
check_disk
k3d image import --mode direct --cluster "$cluster" "${images[@]}"
check_disk
k create namespace "$namespace" --dry-run=client -o yaml | k apply -f -
k apply --server-side -f deploy/helm/nexus/crds
k wait --for=condition=Established crd "${crds[@]}" --timeout=60s

random_file() {
  [[ -s "$state/$1" ]] || openssl rand -hex 24 | tr -d '\n' >"$state/$1"
}
secret() {
  local name=$1
  shift
  k create secret generic "$name" --dry-run=client -o yaml "$@" | k apply --server-side -f -
}
[[ -s "$state/jwt.pem" ]] || "$state/nexusctl" tokens keygen -out "$state/jwt.pem"
"$state/nexusctl" tokens mint -role proxy -id '*' -ttl 168h -key "$state/jwt.pem" |
  tr -d '\n' >"$state/proxy-token"
random_file forwarding
random_file postgres-password
printf 'postgres://nexus:%s@nexus-local-postgres:5432/nexus?sslmode=disable' \
  "$(cat "$state/postgres-password")" >"$state/postgres-dsn"
secret nexus-jwt --from-file="private-key.pem=$state/jwt.pem"
secret nexus-runtime --from-file="NEXUS_VELOCITY_SECRET=$state/forwarding"
secret nexus-proxy-token --from-file="NEXUS_TOKEN=$state/proxy-token"
secret nexus-postgres --from-file="dsn=$state/postgres-dsn" --from-file="password=$state/postgres-password"
for role in controlplane proxy; do
  random_file "nats-$role-password"
  printf 'nats://%s:%s@nexus-nats:4222' "$role" "$(cat "$state/nats-$role-password")" >"$state/nats-$role-url"
  secret "nexus-nats-$role" --from-file="NEXUS_NATS_URL=$state/nats-$role-url" \
    --from-file="password=$state/nats-$role-password"
done
if [[ ! -s "$state/nats-auth-values.yaml" ]]; then
  docker run --rm --network none --user 0:0 --mount "type=bind,source=$state,target=/fixture" \
    "nexus.local/nexus-controlplane:$tag" nats-keys /fixture/nats-auth |
    awk -F= 'BEGIN {print "nats:\n  perServer:"}
      $1 == "nats.perServer.issuer" {print "    issuer: " $2}
      $1 == "nats.perServer.xkey" {print "    xkey: " $2}' >"$state/nats-auth-values.yaml.tmp"
  mv "$state/nats-auth-values.yaml.tmp" "$state/nats-auth-values.yaml"
fi
secret nexus-nats-workload-auth --from-file="account.seed=$state/nats-auth/account.seed" \
  --from-file="curve.seed=$state/nats-auth/curve.seed"
for entry in nexus-minio-admin:minio nexus-snapshot-reader:snapshot nexus-template-reader:template; do
  name=${entry%%:*}
  credential=${entry##*:}
  random_file "$credential-access"
  random_file "$credential-secret"
  secret "$name" --from-file="AWS_ACCESS_KEY_ID=$state/$credential-access" \
    --from-file="AWS_SECRET_ACCESS_KEY=$state/$credential-secret"
done

k apply -f deploy/local/postgres-k3d.yaml
k apply -f "$e2e/world.yaml"
k rollout status statefulset/nexus-local-postgres --timeout=180s
helm_release "$tag"
if (( rebuilt )); then
  # Same tag, new image: restart Helm workloads and recreate idle fleet members on the new build.
  for deployment in nexus-controlplane nexus-operator nexus-proxy; do
    k rollout restart "deployment/$deployment"
    k rollout status "deployment/$deployment" --timeout=300s
  done
  k delete minecraftservers -l nexus.jcedeno.us/fleet --wait=false
  k wait --for=delete pod -l nexus.jcedeno.us/fleet --timeout=240s
fi
# FightClub starts paused (values-e2e.yaml); run.sh warms it after checking the lobby.
selector="nexus.jcedeno.us/fleet=lobby"
k wait --for=create pod -l "$selector" --timeout=180s
k wait --for=condition=Ready pod -l "$selector" --timeout=420s
printf 'PASS cluster, Helm workloads and warm lobby ready in %ss. Run %s/run.sh for lifecycle assertions.\n' \
  "$((SECONDS - started))" "$e2e"

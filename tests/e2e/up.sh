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

check_disk
if [[ $# == 0 ]]; then
  (cd services && go build -o "$state/nexusctl" ./cmd/nexusctl)
  ./gradlew --no-daemon --max-workers=2 --console=plain pluginJars

  # Scope the BuildKit container and its cache to this run.
  if ! docker buildx inspect "nexus-$tag" >/dev/null 2>&1; then
    docker buildx create --name "nexus-$tag" --driver docker-container >/dev/null
  fi
fi
[[ -x "$state/nexusctl" ]] || die "Missing E2E CLI. Run up.sh without --reuse-images."
build_image() {
  check_disk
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
        paper_dockerfile=deploy/docker/paper-runtime/Dockerfile
        # Workaround (see Findings): the agent imports internal/platform/workload, which the
        # runtime Dockerfile does not copy into its build stage. Patch a private copy if needed.
        if ! grep -q 'services/internal/platform' "$paper_dockerfile"; then
          printf 'WARN %s omits services/internal/platform; building from a patched copy.\n' "$paper_dockerfile"
          awk '{print} $0 == "COPY services/internal/agent ./internal/agent" {print "COPY services/internal/platform ./internal/platform"}' \
            "$paper_dockerfile" >"$state/paper-runtime.Dockerfile"
          grep -q 'services/internal/platform' "$state/paper-runtime.Dockerfile" || die "Could not patch $paper_dockerfile."
          paper_dockerfile="$state/paper-runtime.Dockerfile"
        fi
        build_image -t "$image" -f "$paper_dockerfile" . ;;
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

check_disk
if cluster_exists; then
  k3d cluster start "$cluster" --wait --timeout 3m
else
  k3d cluster create --config "$e2e/k3d.yaml" --runtime-label "nexus.e2e.owner=$tag@server:0" \
    ${cluster_args[@]+"${cluster_args[@]}"} --wait --timeout 3m
fi
k3d kubeconfig get "$cluster" >"$KUBECONFIG.tmp"
mv "$KUBECONFIG.tmp" "$KUBECONFIG"
kubectl wait --for=condition=Ready node --all --timeout=120s
check_disk
k3d image import --cluster "$cluster" "${images[@]}"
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
for role in controlplane proxy agent lobby; do
  random_file "nats-$role-password"
  printf 'nats://%s:%s@nexus-nats:4222' "$role" "$(cat "$state/nats-$role-password")" >"$state/nats-$role-url"
  secret "nexus-nats-$role" --from-file="NEXUS_NATS_URL=$state/nats-$role-url" \
    --from-file="password=$state/nats-$role-password"
done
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
helm upgrade --install nexus deploy/helm/nexus --namespace "$namespace" --skip-crds \
  --wait --wait-for-jobs --timeout 6m -f deploy/helm/nexus/values-dev.yaml -f "$e2e/values-e2e.yaml" \
  --set-string "global.imageTag=$tag" --set-string "minio.image=nexus.local/nexus-minio:$tag"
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

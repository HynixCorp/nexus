#!/usr/bin/env bash
set -euo pipefail
umask 077

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
cd "$root"
local_dir="$root/deploy/local"
state="$local_dir/run"
cluster=nexus-dev
namespace=nexus

for command in docker k3d kubectl helm go openssl java; do
  if ! command -v "$command" >/dev/null; then
    printf 'Required command is missing: %s\n' "$command" >&2
    exit 1
  fi
done
docker info >/dev/null
for dockerfile in deploy/docker/{services,paper-runtime,velocity}/Dockerfile; do
  if [[ ! -f "$dockerfile" ]]; then
    printf 'Required Dockerfile is missing: %s\n' "$dockerfile" >&2
    exit 1
  fi
done
if ! command -v git >/dev/null || ! git rev-parse --is-inside-work-tree >/dev/null; then
  printf 'Run this script from a Nexus Git checkout.\n' >&2
  exit 1
fi

mkdir -p "$state"
secret_files=(forwarding postgres-password minio-access minio-secret snapshot-access snapshot-secret template-access template-secret)
for role in controlplane proxy agent lobby official; do
  secret_files+=("nats-$role-password")
done
for name in "${secret_files[@]}"; do
  if [[ ! -s "$state/$name" ]]; then
    openssl rand -hex 24 | tr -d '\n' >"$state/$name.tmp"
    mv "$state/$name.tmp" "$state/$name"
  fi
done
printf 'postgres://nexus:%s@nexus-local-postgres:5432/nexus?sslmode=disable' \
  "$(cat "$state/postgres-password")" >"$state/postgres-dsn"
cd "$root/services"
go build -o "$state/nexusctl" ./cmd/nexusctl
cd "$root"
if [[ ! -e "$state/jwt.pem" ]]; then
  "$state/nexusctl" tokens keygen -out "$state/jwt.pem"
fi
"$state/nexusctl" tokens mint -role proxy -id '*' -ttl 168h -key "$state/jwt.pem" | tr -d '\n' >"$state/proxy-token"

# Use a new tag so both existing controllers and game templates pick up rebuilt images.
image_tag="dev-$(git rev-parse --short HEAD)-$(openssl rand -hex 3)"
minio_image="nexus.local/nexus-minio:$image_tag"
docker buildx build --load -t "$minio_image" "$local_dir/minio"
images=("$minio_image")
./gradlew --no-daemon pluginJars
for service in controlplane operator autoscaler; do
  image="nexus.local/nexus-$service:$image_tag"
  docker buildx build --load -f deploy/docker/services/Dockerfile --build-arg "SERVICE=$service" -t "$image" .
  images+=("$image")
done
for runtime in paper-runtime velocity; do
  image="nexus.local/nexus-${runtime%-runtime}:$image_tag"
  docker buildx build --load -f "deploy/docker/$runtime/Dockerfile" -t "$image" .
  images+=("$image")
done

if ! k3d cluster list --no-headers | awk -v name="$cluster" '$1==name {found=1} END {exit !found}'; then
  k3d cluster create --config "$local_dir/k3d.yaml" --wait --timeout 3m
else
  k3d cluster start "$cluster" --wait --timeout 3m
fi
k3d kubeconfig get "$cluster" >"$state/kubeconfig"
export KUBECONFIG="$state/kubeconfig"
k3d image import --cluster "$cluster" "${images[@]}"

kubectl create namespace "$namespace" --dry-run=client -o yaml | kubectl apply -f -
kubectl apply --server-side -f deploy/helm/nexus/crds
kubectl wait --for=condition=Established crd \
  minecraftservers.nexus.jcedeno.us servertemplates.nexus.jcedeno.us \
  serverfleets.nexus.jcedeno.us nodepools.nexus.jcedeno.us --timeout=60s

# Server-side apply avoids a last-applied annotation containing the Secret payload.
kubectl -n "$namespace" create secret generic nexus-jwt --dry-run=client -o yaml \
  --from-file="private-key.pem=$state/jwt.pem" | kubectl apply --server-side -f -
kubectl -n "$namespace" create secret generic nexus-runtime --dry-run=client -o yaml \
  --from-file="NEXUS_VELOCITY_SECRET=$state/forwarding" | kubectl apply --server-side -f -
for role in controlplane proxy agent lobby official; do
  printf 'nats://%s:%s@nexus-nats:4222' "$role" "$(cat "$state/nats-$role-password")" >"$state/nats-$role-url"
  kubectl -n "$namespace" create secret generic "nexus-nats-$role" --dry-run=client -o yaml \
    --from-file="NEXUS_NATS_URL=$state/nats-$role-url" --from-file="password=$state/nats-$role-password" | \
    kubectl apply --server-side -f -
done
for entry in nexus-minio-admin:minio nexus-snapshot-reader:snapshot nexus-template-reader:template; do
  name="${entry%%:*}"
  credential="${entry##*:}"
  kubectl -n "$namespace" create secret generic "$name" --dry-run=client -o yaml \
    --from-file="AWS_ACCESS_KEY_ID=$state/$credential-access" --from-file="AWS_SECRET_ACCESS_KEY=$state/$credential-secret" | \
    kubectl apply --server-side -f -
done
kubectl -n "$namespace" create secret generic nexus-proxy-token --dry-run=client -o yaml \
  --from-file="NEXUS_TOKEN=$state/proxy-token" | kubectl apply --server-side -f -
kubectl -n "$namespace" create secret generic nexus-postgres --dry-run=client -o yaml \
  --from-file="dsn=$state/postgres-dsn" --from-file="password=$state/postgres-password" | \
  kubectl apply --server-side -f -
kubectl -n "$namespace" apply -f "$local_dir/postgres-k3d.yaml"
kubectl -n "$namespace" rollout status statefulset/nexus-local-postgres --timeout=180s

values=(-f deploy/helm/nexus/values-dev.yaml)
if [[ -n "${NEXUS_DEV_VALUES:-}" ]]; then
  values+=(-f "$NEXUS_DEV_VALUES")
fi
helm upgrade --install nexus deploy/helm/nexus --namespace "$namespace" --skip-crds \
  --wait --wait-for-jobs --timeout 8m "${values[@]}" --set-string "global.imageTag=$image_tag" --set-string "minio.image=$minio_image"
kubectl -n "$namespace" wait --for=create pod -l nexus.jcedeno.us/fleet=lobby --timeout=120s
kubectl -n "$namespace" wait --for=condition=Ready pod -l nexus.jcedeno.us/fleet=lobby --timeout=240s

printf '\nMinecraft: play.localhost:25565\nKubeconfig: %s\nCLI: %s\n' "$state/kubeconfig" "$state/nexusctl"

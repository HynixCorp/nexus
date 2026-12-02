#!/usr/bin/env bash
# shellcheck shell=bash

e2e=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$e2e/../.." && pwd)
artifacts="$e2e/run"
state="$artifacts/active"
cluster=nexus-e2e
namespace=nexus
crds=(minecraftservers.nexus.jcedeno.us servertemplates.nexus.jcedeno.us
      serverfleets.nexus.jcedeno.us nodepools.nexus.jcedeno.us)
components=(controlplane operator paper velocity minio)
node_memory=3328

die() {
  printf '%s\n' "$*" >&2
  exit 1
}

require() {
  for command in "$@"; do
    command -v "$command" >/dev/null || die "Required command is missing: $command"
  done
}

check_disk() {
  local available
  available=$(df -Pk "$root" | awk 'NR == 2 {print $4}')
  [[ "$available" -ge $((12 * 1024 * 1024)) ]] ||
    die "Fewer than 12 GiB available. Stopping before a disk-heavy step."
}

wait_for_host() {
  local load memory
  check_disk
  memory=$(docker info --format '{{.MemTotal}}')
  [[ "$memory" -ge $(((node_memory + 1024) * 1024 * 1024)) ]] ||
    die "Docker VM has $memory bytes. Reserve ${node_memory} MiB for k3s and 1024 MiB for Docker."
  printf 'Docker VM memory: %s bytes. k3s node cap: %s MiB.\n' "$memory" "$node_memory"
  load=$(sysctl -n vm.loadavg) || return
  while awk '$2 > 14 {exit 0} {exit 1}' <<<"$load"; do
    printf 'Waiting for one-minute host load to fall below 14: %s\n' "$load"
    sleep 20
    check_disk
    load=$(sysctl -n vm.loadavg) || return
  done
  printf 'Host load %s permits a build or cluster operation.\n' "$load"
  check_disk
}

helm_release() {
  local image_tag=$1
  shift
  helm upgrade --install nexus "$root/deploy/helm/nexus" --namespace "$namespace" --skip-crds \
    --wait --wait-for-jobs --timeout 6m -f "$root/deploy/helm/nexus/values-dev.yaml" \
    -f "$state/fleets.yaml" -f "$e2e/values-e2e.yaml" -f "$state/nats-auth-values.yaml" \
    --set-string "global.imageTag=$image_tag" --set-string "minio.image=nexus.local/nexus-minio:$tag" "$@"
}

cluster_exists() {
  k3d cluster list --no-headers | awk -v name="$cluster" '$1 == name {found=1} END {exit !found}'
}

require_cluster_owner() {
  local owner
  owner=$(docker inspect --format '{{index .Config.Labels "nexus.e2e.owner"}}' "k3d-$cluster-server-0")
  [[ "$owner" == "$tag" ]] || die "Cluster $cluster is owned by a different run."
}

load_state() {
  [[ -s "$state/tag" ]] || die "No E2E stack is recorded in $state."
  tag=$(cat "$state/tag")
  [[ "$tag" =~ ^e2e-[0-9a-f]{12}$ ]] || die "Invalid E2E image tag in $state/tag."
  export KUBECONFIG="$state/kubeconfig"
}

k() {
  kubectl -n "$namespace" "$@"
}

diagnostics() {
  local directory="$artifacts/diagnostics"
  [[ -s "${KUBECONFIG:-}" ]] || return 0
  mkdir -p "$directory"
  k get nodes,pods,svc,pvc -o wide >"$directory/resources.txt" 2>&1 || true
  k get minecraftservers,serverfleets -o yaml >"$directory/lifecycle.yaml" 2>&1 || true
  k get events --sort-by=.metadata.creationTimestamp >"$directory/events.txt" 2>&1 || true
  k describe pods >"$directory/pods.txt" 2>&1 || true
  for pod in $(k get pods -o name); do
    k logs "$pod" --all-containers --tail=250 >"$directory/${pod#pod/}.log" 2>&1 || true
    if k logs "$pod" --previous --tail=250 >"$directory/${pod#pod/}-previous.log" 2>&1; then
      continue
    fi
    rm -f "$directory/${pod#pod/}-previous.log"
  done
  printf 'Cluster diagnostics saved in %s\n' "$directory"
}

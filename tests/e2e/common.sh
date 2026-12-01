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
  available=$(df -Pk ~ | awk 'NR == 2 {print $4}')
  [[ "$available" -ge $((6 * 1024 * 1024)) ]] || die "Fewer than 6 GiB available. Stopping before a disk-heavy step."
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
  [[ -s "$KUBECONFIG" ]] || return 0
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

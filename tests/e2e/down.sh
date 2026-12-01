#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

if [[ ! -s "$state/tag" ]]; then
  printf 'No E2E stack owned by this checkout.\n'
  exit 0
fi
require docker k3d
load_state
docker info >/dev/null
if cluster_exists; then
  require_cluster_owner
  k3d cluster delete "$cluster"
fi
if docker buildx inspect "nexus-$tag" >/dev/null 2>&1; then
  docker buildx rm "nexus-$tag"
fi
for component in "${components[@]}"; do
  image="nexus.local/nexus-$component:$tag"
  if docker image inspect "$image" >/dev/null 2>&1; then
    docker image rm "$image"
  fi
done
# State contains the kubeconfig and fixture credentials. Keep only diagnostic artifacts.
rm -r "$state"
df -h ~

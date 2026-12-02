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
  # The builder belongs to this run. Removing it reclaims its entire cache.
  docker buildx rm "nexus-$tag"
fi
for component in "${components[@]}"; do
  for image in "nexus.local/nexus-$component:$tag" "nexus.local/nexus-$component:$tag-upgrade"; do
    if docker image inspect "$image" >/dev/null 2>&1; then
      docker image rm "$image"
    fi
  done
done
if [[ -s "$state/superseded-image-ids" ]]; then
  while IFS= read -r image; do
    [[ "$image" =~ ^sha256:[0-9a-f]{64}$ ]] || die "Unexpected image ID in E2E state."
    if [[ "$(docker image inspect --format '{{len .RepoTags}}' "$image" 2>/dev/null)" == 0 ]]; then
      docker image rm "$image"
    fi
  done <"$state/superseded-image-ids"
fi
# State contains the kubeconfig and fixture credentials. Keep only diagnostic artifacts.
rm -r "$state"
df -h ~

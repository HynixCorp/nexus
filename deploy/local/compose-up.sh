#!/usr/bin/env bash
set -euo pipefail
umask 077

cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
state="$PWD/run/compose"
mkdir -p "$state"

if [[ -s "$state/kubeconfig" && ! -e "$state/jwt.pem" ]]; then
  (cd ../../services && go run ./cmd/nexusctl tokens keygen -out "$state/jwt.pem")
fi
if [[ ! -s "$state/credentials.env" ]]; then
  postgres_password=$(openssl rand -hex 24)
  minio_access=$(openssl rand -hex 12)
  minio_secret=$(openssl rand -hex 24)
  {
    printf 'NEXUS_LOCAL_POSTGRES_PASSWORD=%s\n' "$postgres_password"
    printf 'NEXUS_LOCAL_MINIO_ACCESS=%s\n' "$minio_access"
    printf 'NEXUS_LOCAL_MINIO_SECRET=%s\n' "$minio_secret"
  } >"$state/credentials.env.tmp"
  mv "$state/credentials.env.tmp" "$state/credentials.env"
fi
compose=(docker compose --env-file "$state/credentials.env" -f compose.yaml)
"${compose[@]}" build minio
if [[ -s "$state/kubeconfig" ]]; then
  compose+=(--profile controlplane)
elif [[ $# -eq 0 ]]; then
  printf 'Starting dependencies. Add %s/kubeconfig to enable the control plane.\n' "$state" >&2
fi
exec "${compose[@]}" up -d "$@"

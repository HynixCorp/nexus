#!/usr/bin/env bash
# Build the load executable and run it against a disposable PostgreSQL schema.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
cd "$root"
profile=${1:-smoke}
if (( $# )); then shift; fi
reports=${LOAD_REPORT_DIR:-"$root/tools/bots/build/reports/load"}
binaries=${LOAD_BIN_DIR:-"$root/tools/bots/build/bin"}
chart=${LOAD_CHART:-"$root/deploy/helm/nexus/values.yaml"}

if [[ ${LOAD_PREBUILT:-0} != 1 ]]; then
  mkdir -p "$binaries"
  (cd services && go build -p "${LOAD_GO_PARALLELISM:-4}" -o "$binaries/" ./cmd/controlplane ./cmd/loadgen)
fi

if [[ -z ${LOAD_DATABASE_URL:-} ]]; then
  cluster=$(mktemp -d)
  pg=${LOAD_POSTGRES_BIN:-}
  trap 'if [[ -x "$pg/pg_ctl" && -d "$cluster/data" ]]; then "$pg/pg_ctl" -D "$cluster/data" -m fast -w stop >/dev/null || :; fi; rm -rf "$cluster"' EXIT
  if [[ -z $pg ]] && command -v pg_config >/dev/null; then
    pg=$(pg_config --bindir)
  fi
  if [[ ! -x "$pg/initdb" ]]; then
    shopt -s nullglob
    archives=("$HOME"/.embedded-postgres-go/embedded-postgres-binaries-"$(uname -s | tr '[:upper:]' '[:lower:]')"-*.txz)
    archive=${LOAD_POSTGRES_ARCHIVE:-}
    if [[ -z $archive && ${#archives[@]} == 1 ]]; then archive=${archives[0]}; fi
    if [[ -z $archive ]]; then
      echo "Set LOAD_DATABASE_URL, LOAD_POSTGRES_BIN, or LOAD_POSTGRES_ARCHIVE." >&2
      exit 1
    fi
    mkdir "$cluster/install"
    tar -xJf "$archive" -C "$cluster/install"
    pg="$cluster/install/bin"
  fi
  port=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
  "$pg/initdb" --no-locale -E UTF8 -A trust -U load -D "$cluster/data" >/dev/null
  "$pg/pg_ctl" -D "$cluster/data" -l "$cluster/postgres.log" -o "-h 127.0.0.1 -p $port -k $cluster" -w start >/dev/null
  export LOAD_DATABASE_URL="postgres://load@127.0.0.1:$port/postgres?sslmode=disable"
fi

run() {
  local name=$1
  shift
  "$binaries/loadgen" -controlplane "$binaries/controlplane" -chart "$chart" -report "$reports/$name" "$@"
}

case "$profile" in
  smoke) run smoke -servers 60 -players 64 -workers 8 -operations 125 -timeout 2m "$@" ;;
  full)
    run directory-500 -workload infrastructure -servers 500 -workers 16 -operations 750 "$@"
    run directory-2000 -workload infrastructure -servers 2000 -workers 16 -operations 750 "$@"
    run results -workload results -servers 3 -workers 16 -operations 1001 "$@"
    run economy -workload economy -servers 3 -workers 16 -operations 750 "$@"
    for players in 1000 5000 20000; do
      run "match-$players" -workload matchmaking -servers 500 -players "$players" -workers 16 -operations 150 "$@"
    done ;;
  custom) run custom "$@" ;;
  *) echo "Usage: $0 {smoke|full|custom} [loadgen flags]" >&2; exit 2 ;;
esac

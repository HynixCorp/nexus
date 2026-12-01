#!/usr/bin/env bash
set -euo pipefail
umask 077
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

require kubectl curl jq python3 docker openssl uuidgen
load_state
[[ -s "$KUBECONFIG" ]] || die "Run up.sh before run.sh."
wake_method="${NEXUS_E2E_WAKE:-ping}"
# On a shared Docker Desktop VM only one Paper JVM fits beside the platform. By default the run
# is serial: the E2E values start FightClub paused, scenario A checks the lobby and then FightClub
# one at a time, and survival runs with both fleets paused. NEXUS_E2E_SERIAL=0 keeps both fleets
# warm throughout and adds the two-lobby scale-up check (needs ~3 GiB free in the Docker VM).
serial="${NEXUS_E2E_SERIAL:-1}"
lobby_spec='{"spec":{"minReplicas":1,"maxReplicas":2,"buffer":1}}'
fightclub_spec='{"spec":{"minReplicas":0,"maxReplicas":1,"buffer":1}}'
paused_spec='{"spec":{"minReplicas":0,"maxReplicas":0,"buffer":0}}'
[[ "$wake_method" == ping || "$wake_method" == api ]] || die "NEXUS_E2E_WAKE must be ping or api."
started=$SECONDS
failed=0
pids=()
trace="$artifacts/survival-phases.tsv"
: >"$trace"
exec > >(tee "$artifacts/run.log") 2>&1

cleanup() {
  local result=$?
  for pid in ${pids[@]+"${pids[@]}"}; do
    kill "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  done
  if (( result != 0 )); then diagnostics; fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

wait_until() {
  local timeout=$1 description=$2 deadline
  shift 2
  deadline=$((SECONDS + timeout))
  until "$@"; do
    if (( SECONDS >= deadline )); then
      printf 'Timed out after %ss waiting for %s\n' "$timeout" "$description" >&2
      return 1
    fi
    sleep 2
  done
}

forward() {
  local name=$1 target=$2 remote=$3 log pid output
  log="$artifacts/forward-$name.log"
  kubectl -n "$namespace" port-forward --address 127.0.0.1 "$target" ":$remote" >"$log" 2>&1 &
  pid=$!
  pids+=("$pid")
  for attempt in {1..100}; do
    output=$(awk '/^Forwarding from 127\.0\.0\.1:/ {sub(/127\.0\.0\.1:/,"",$3);print $3;exit}' "$log")
    if [[ -n "$output" ]]; then
      forwarded_url="http://127.0.0.1:$output"
      return 0
    fi
    kill -0 "$pid" 2>/dev/null || break
    sleep 0.1
  done
  cat "$log" >&2
  return 1
}

http() {
  curl --fail --silent --show-error --max-time 5 "$@"
}

cli() {
  NEXUS_TOKEN="$admin_token" "$state/nexusctl" -url "$control_url" -o json "$@"
}

resources() {
  local stage=$1
  {
    printf '\n%s\n' "$stage"
    date -u
    k get pods -o wide
    k top pods --containers || true
    docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' \
      "k3d-$cluster-server-0" "k3d-$cluster-agent-0" "k3d-$cluster-serverlb" || true
  } >>"$artifacts/resources.log" 2>&1
}

pod_ready() {
  k get pod "$1" -o json | jq -e 'any(.status.conditions[]?; .type == "Ready" and .status == "True")' >/dev/null
}

fleet_status() {
  k get serverfleet "$1" -o json | jq -e --argjson expected "$2" \
    '.status.replicas == $expected and .status.readyReplicas == $expected and .status.joinableReplicas == $expected' >/dev/null
}

fleet_members() {
  k get minecraftservers -o json -l "nexus.jcedeno.us/fleet=$1"
}

check_fleet_member() {
  local name=$1
  local id
  id=$(fleet_members "$name" | jq -er --arg fleet "$name" \
    '[.items[] | select(.spec.fleet == $fleet and .status.phase == "Ready")] | first.metadata.name') || return
  pod_ready "$id" || return
  # The Pod Ready condition is driven by the kubelet probe at the agent's :9101/readyz.
  printf '%s\n' "$id"
}

platform() {
  k wait --for=condition=Established crd "${crds[@]}" --timeout=30s || return
  forward controlplane svc/nexus-controlplane 8080 || return
  control_url=$forwarded_url
  wait_until 30 'control plane /readyz' http "$control_url/readyz" || return
  forward operator deployment/nexus-operator 8081 || return
  http "$forwarded_url/healthz" && http "$forwarded_url/readyz" || return
  forward nats pod/nexus-nats-0 8222 || return
  http "$forwarded_url/jsz?accounts=true&streams=true" >"$artifacts/nats-jsz.json" || return
  jq -e '[.. | objects | .name // empty] | index("KV_nexus_servers") != null and index("KV_nexus_players") != null' \
    "$artifacts/nats-jsz.json" >/dev/null || return
  if [[ "$serial" == 1 ]]; then
    warm_fleet lobby 1 || return
    resources lobby-ready
    pause_fleet lobby || return
    k patch serverfleet fightclub-solo --type merge -p "$fightclub_spec" || return
    warm_fleet fightclub-solo 1 || return
    resources fightclub-ready
    pause_fleet fightclub-solo || return
  else
    k patch serverfleet fightclub-solo --type merge -p "$fightclub_spec" || return
    warm_fleet lobby 1 || return
    warm_fleet fightclub-solo 1 || return
    resources fleet-ready
  fi
}

warm_fleet() {
  local first old_uid backfill new_uid start
  if [[ "$serial" == 1 ]]; then
    k patch serverfleet lobby --type merge -p "$lobby_spec" || return
  fi
  wait_until 420 'lobby ready before disruption' fleet_status lobby 1 || return
  first=$(check_fleet_member lobby) || return
  old_uid=$(k get pod "$first" -o jsonpath='{.metadata.uid}') || return
  start=$SECONDS
  k delete minecraftserver "$first" --wait=false || return
  k wait --for=delete "pod/$first" --timeout=180s || return
  wait_until 420 'lobby backfilled' lobby_backfilled "$first" || return
  backfill=$(check_fleet_member lobby) || return
  new_uid=$(k get pod "$backfill" -o jsonpath='{.metadata.uid}') || return
  [[ "$backfill" != "$first" && "$new_uid" != "$old_uid" ]] || return
  printf 'Lobby backfill took %ss (%s → %s)\n' "$((SECONDS - start))" "$first" "$backfill"
  resources lobby-backfilled
  [[ "$serial" == 1 ]] && return 0
  k patch serverfleet lobby --type merge -p '{"spec":{"buffer":2}}' || return
  start=$SECONDS
  local scale_result=0
  wait_until 300 'two ready, joinable lobby replicas after scaling up' fleet_status lobby 2 || scale_result=1
  printf 'Lobby scale-up observation took %ss\n' "$((SECONDS - start))"
  k patch serverfleet lobby --type merge -p '{"spec":{"buffer":1}}' || return
  start=$SECONDS
  wait_until 180 'one ready, joinable lobby replica after scaling down' fleet_status lobby 1 || return
  printf 'Lobby scale-down took %ss\n' "$((SECONDS - start))"
  fleet_status fightclub-solo 1 || return
  resources fleet-scaled-down
  return "$scale_result"
}

fleet_drained() {
  fleet_members "$1" | jq -e '.items | length == 0' >/dev/null &&
    [[ -z "$(k get pods -l "nexus.jcedeno.us/fleet=$1" -o name)" ]]
}

delete_survival() {
  local start=$SECONDS
  cli servers delete "$server" >"$artifacts/delete.json" || return
  wait_until 300 'survival MinecraftServer and pod deleted' survival_gone || return
  printf 'Survival world deleted in %ss\n' "$((SECONDS - start))"
  resources survival-deleted
}

survival_gone() {
  [[ -z "$(k get minecraftserver "$server" --ignore-not-found -o name)" &&
     -z "$(k get pod "$server" --ignore-not-found -o name)" ]]
}

lobby_backfilled() {
  local current
  fleet_status lobby 1 || return
  current=$(check_fleet_member lobby) || return
  [[ "$current" != "$1" ]]
}

scenario() {
  local label=$1 elapsed=$SECONDS
  shift
  if "$@"; then
    printf 'PASS %s (%ss)\n' "$label" "$((SECONDS - elapsed))"
    return 0
  fi
  printf 'FAIL %s (%ss)\n' "$label" "$((SECONDS - elapsed))"
  failed=1
  return 1
}

scenario 'A platform, broker buckets and warm fleets' platform || true
scenario 'B create survival, ResolveHost and Velocity MOTD' create_survival || true
if [[ "${survival_seeded:-0}" == 1 ]]; then
  scenario 'C idle hibernation, final receipt and pod removal' hibernate || true
  if [[ "${survival_hibernated:-0}" == 1 ]]; then
    scenario 'D wake, restore marker and Velocity MOTD' wake || true
  else
    printf 'SKIP D wake (server did not reach Hibernated)\n'
  fi
else
  printf 'SKIP C idle hibernation and D wake (server did not reach Ready with the marker)\n'
fi
if [[ -n "${server:-}" ]]; then
  scenario 'D2 delete survival world' delete_survival || true
fi
scenario 'E lobby backfill (and scale up/down unless serial)' fleet || true
printf 'E2E checks finished in %ss\n' "$((SECONDS - started))"
exit "$failed"

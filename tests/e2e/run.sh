#!/usr/bin/env bash
set -euo pipefail
umask 077
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

require kubectl curl jq python3 docker openssl uuidgen helm
load_state
[[ -s "$KUBECONFIG" ]] || die "Run up.sh before run.sh."
wake_method="${NEXUS_E2E_WAKE:-ping}"
lobby_spec='{"spec":{"minReplicas":1,"maxReplicas":1,"buffer":1}}'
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

# Re-establish the control-plane port-forward when its pod restarted (the forward dies with the pod).
control() {
  if [[ -z "${control_url:-}" ]] || ! http "$control_url/healthz" >/dev/null 2>&1; then
    [[ -z "${control_url:-}" ]] || printf 'Control-plane port-forward lost; reconnecting\n'
    wait_until 120 'control-plane Service endpoint' controlplane_ready || return
    forward controlplane svc/nexus-controlplane 8080 || return
    control_url=$forwarded_url
    wait_until 60 'control plane /readyz' probe "$control_url/readyz" || return
  fi
}

controlplane_ready() {
  k get deploy nexus-controlplane -o json | jq -e '.status.readyReplicas // 0 >= 1' >/dev/null
}

probe() {
  http "$@" >/dev/null
}

cli() {
  control || return
  NEXUS_TOKEN="$admin_token" "$state/nexusctl" -url "$control_url" -o json "$@"
}

rpc() {
  control || return
  curl --fail-with-body --silent --show-error --max-time 10 "$control_url/nexus.v1.$1" \
    -H "Authorization: Bearer $admin_token" -H 'Content-Type: application/json' \
    -H 'Connect-Protocol-Version: 1' --data-binary "$2"
}

sql() {
  k exec nexus-local-postgres-0 -- psql -XAt -v ON_ERROR_STOP=1 -U nexus -d nexus -c "$1"
}

resources() {
  local stage=$1
  {
    printf '\n%s\n' "$stage"
    date -u
    k get pods -o wide
    docker exec "k3d-$cluster-server-0" crictl stats || true
    docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' \
      $(docker ps --format '{{.Names}}' --filter "name=^k3d-$cluster-") || true
    docker exec "k3d-$cluster-server-0" sh -c 'grep -E "MemAvailable|SwapFree" /proc/meminfo; cat /proc/pressure/memory' || true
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
  wait_until 30 'control plane /readyz' probe "$control_url/readyz" || return
  forward operator deployment/nexus-operator 8081 || return
  probe "$forwarded_url/healthz" && probe "$forwarded_url/readyz" || return
  forward nats pod/nexus-nats-0 8222 || return
  http "$forwarded_url/jsz?accounts=true&streams=true" >"$artifacts/nats-jsz.json" || return
  jq -e '[.. | objects | .name // empty] | index("KV_nexus_servers") != null and index("KV_nexus_players") != null' \
    "$artifacts/nats-jsz.json" >/dev/null || return
  warm_fleet lobby 1 || return
  resources lobby-ready
  pause_fleet lobby || return
  k patch serverfleet fightclub-solo --type merge -p "$fightclub_spec" || return
  warm_fleet fightclub-solo 1 || return
  resources fightclub-ready
  pause_fleet fightclub-solo
}

warm_fleet() {
  local name=$1 count=$2 start=$SECONDS member
  wait_until 420 "$name joinable replica" fleet_status "$name" "$count" || return
  member=$(check_fleet_member "$name") || return
  printf 'Fleet %s has %s Ready, joinable replica(s) (%s), observed after %ss\n' "$name" "$count" "$member" "$((SECONDS - start))"
}

pause_fleet() {
  local start=$SECONDS
  k patch serverfleet "$1" --type merge -p "$paused_spec" || return
  wait_until 240 "$1 fleet drained to zero" fleet_drained "$1" || return
  printf 'Fleet %s paused in %ss to stay within the memory budget\n' "$1" "$((SECONDS - start))"
}

fleet_drained() {
  # The operator retains terminated fleet records for a minute. Only their pods
  # consume the memory budget, and each retained record must confirm retirement.
  fleet_members "$1" | jq -e 'all(.items[]; .metadata.generation as $generation |
    .status.phase == "Terminated" and any(.status.conditions[]?;
      .type == "RetirementConfirmed" and .status == "True" and .observedGeneration == $generation))' >/dev/null &&
    [[ -z "$(k get pods -l "nexus.jcedeno.us/fleet=$1" -o name)" ]]
}

slp() {
  python3 "$e2e/status_ping.py" "$hostname"
}

ready_motd() {
  local actual
  actual=$(slp) || return
  printf 'Velocity status for %s: %s\n' "$hostname" "$actual"
  [[ "$actual" == "$display_name"$'\n'"$motd" ]]
}

ready_route() {
  cli servers resolve -ping "$hostname" >"$artifacts/resolve.json" || return
  jq -e --arg id "$server" --arg motd "$motd" \
    '.server.id == $id and .server.phase == "SERVER_PHASE_READY" and .server.motd == $motd and (.denyReason // "") == ""' \
    "$artifacts/resolve.json" >/dev/null
}

server_ready() {
  local object pod
  object=$(k get minecraftserver "$server" -o json) || return
  pod=$(jq -er 'select(.status.phase == "Ready") | .status.podName' <<<"$object") || return
  [[ -n "$pod" ]] && pod_ready "$pod"
}

create_survival() {
  local nonce slug created start template
  control || return
  nonce=$(openssl rand -hex 4) || return
  actor=$(uuidgen | tr '[:upper:]' '[:lower:]') || return
  slug="e2e-survival-$nonce"
  display_name="Nexus E2E Survival $nonce"
  motd="Snapshot smoke test $nonce"
  marker="Nexus restored $nonce"
  template=$(k get servertemplate survival-vanilla -o json) || return
  idle=$(jq -er '.spec.lifecycle.idleTimeoutSeconds | select(. > 0)' <<<"$template") || return
  start=$SECONDS
  cli servers create -template survival-vanilla -name "$display_name" -slug "$slug" \
    -visibility public -actor "$actor" >"$artifacts/create.json" || return
  created=$(cat "$artifacts/create.json") || return
  server=$(jq -er '.server.id' <<<"$created") || return
  hostname=$(jq -er --arg host "$slug.play.localhost" '.server.hostnames[] | select(. == $host)' <<<"$created") || return
  jq -e --arg actor "$actor" '.server.ownerUuid == $actor and .server.kind == "SERVER_KIND_PERSISTENT"' \
    <<<"$created" >/dev/null || return

  # Capture short-lived phases and their retirement IDs in API watch order. kubectl's watch printer
  # passes output through a tabwriter, so use a non-whitespace field separator.
  kubectl -n "$namespace" get minecraftserver "$server" --watch -o go-template='{{with .status}}{{.phase}}{{end}}|{{with .metadata.annotations}}{{index . "nexus.jcedeno.us/retirement-id"}}{{end}}|{{.metadata.generation}}|{{with .status}}{{range .conditions}}{{if eq .type "RetirementConfirmed"}}{{.status}}|{{.observedGeneration}}{{end}}{{end}}{{end}}{{"\n"}}' \
    >"$trace" 2>"$artifacts/survival-watch.log" &
  pids+=("$!")
  control || return
  jq -n --arg id "$server" --arg motd "$motd" '{id:$id,motd:$motd}' |
    http "$control_url/nexus.v1.ServerService/UpdateServer" -H "Authorization: Bearer $admin_token" \
      -H 'Content-Type: application/json' -H 'Connect-Protocol-Version: 1' --data-binary @- \
      >"$artifacts/update.json" || return
  wait_until 300 'survival Ready and agent probe passing' server_ready || return
  ready_at=$SECONDS
  printf 'Survival boot from CreateServer to Ready took %ss\n' "$((ready_at - start))"
  original_uid=$(k get pod "$server" -o jsonpath='{.metadata.uid}') || return
  # Prove this file is restored from a different pod's emptyDir.
  k exec "$server" -- sh -c 'printf "%s\n" "$1" > /data/e2e-marker' sh "$marker" || return
  survival_seeded=1
  wait_until 30 'ResolveHost projects the Ready survival world and its MOTD' ready_route || return
  wait_until 30 'dedicated Velocity status MOTD' ready_motd || return
  resources survival-ready
}

has_phase() {
  [[ "$(k get minecraftserver "$server" -o jsonpath='{.status.phase}')" == "$1" ]]
}

seen_phase() {
  awk -F '|' -v phase="$1" -v after="${2:-0}" 'NR > after && $1 == phase {seen=1} END {exit !seen}' "$trace"
}

mc() {
  k exec nexus-minio-0 -- sh -eu -c '
    export MC_CONFIG_DIR=/tmp/nexus-e2e-mc
    mc alias set test http://127.0.0.1:9000 "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" >/dev/null
    mc "$@"
  ' sh "$@"
}

hibernate() {
  local retirement_id key size pod digest
  wait_until "$((idle + 120))" 'idle hibernation (no StopServer call)' has_phase Hibernated || return
  survival_hibernated=1
  printf 'Survival hibernated %ss after first observed Ready (configured idle %ss)\n' \
    "$((SECONDS - ready_at))" "$idle"
  wait_until 5 'Hibernating phase in API watch' seen_phase Hibernating || return
  retirement_id=$(awk -F '|' '$1 == "Hibernating" && $2 != "" {print $2; exit}' "$trace") || return
  [[ -n "$retirement_id" ]] || return
  pod=$(k get pod "$server" --ignore-not-found -o name) || return
  [[ -z "$pod" ]] || return
  k get minecraftserver "$server" -o json >"$artifacts/hibernated.json" || return
  mc cat "test/nexus/servers/$server/latest.json" >"$artifacts/latest.json" || return
  jq -e --arg uid "$original_uid" --arg rid "$retirement_id" --arg prefix "servers/$server/snapshots/" \
    '.pod_uid == $uid and .retirement_id == $rid and .kind == "final"
      and (.key | startswith($prefix) and endswith(".tar.zst"))
      and (.sha256 | test("^[0-9a-f]{64}$")) and .size > 0' "$artifacts/latest.json" >/dev/null || return
  key=$(jq -er '.key' "$artifacts/latest.json") || return
  size=$(jq -er '.size' "$artifacts/latest.json") || return
  jq -e --slurpfile manifest "$artifacts/latest.json" '.spec.lifecycle.desiredState == "Hibernated"
    and (.status.lastSnapshot | .key == $manifest[0].key and .sha256 == $manifest[0].sha256
      and .sizeBytes == $manifest[0].size
      and .retirement_id == $manifest[0].retirement_id and .pod_uid == $manifest[0].pod_uid)' \
    "$artifacts/hibernated.json" >/dev/null || return
  # The control plane stops charging quota only once the operator confirms retirement for this generation.
  wait_until 30 'RetirementConfirmed=True for the current generation' retirement_confirmed || return
  mc stat --json "test/nexus/$key" >"$artifacts/archive-stat.json" || return
  jq -es --arg name "${key##*/}" --argjson size "$size" \
    'any(.[]; .status == "success" and .name == $name and .size == $size)' \
    "$artifacts/archive-stat.json" >/dev/null || return
  digest=$(mc cat "test/nexus/$key" | openssl dgst -sha256 -r) || return
  jq -e --arg digest "${digest%% *}" '.sha256 == $digest' "$artifacts/latest.json" >/dev/null || return
  printf 'Verified MinIO final receipt for pod %s, retirement %s, archive %s (%s bytes)\n' \
    "$original_uid" "$retirement_id" "$key" "$size"
  resources survival-hibernated
}

wake() {
  local start=$SECONDS new_uid restored response previous_lines
  previous_lines=$(awk 'END {print NR}' "$trace") || return
  if [[ "$wake_method" == api ]]; then
    cli servers start "$server" >"$artifacts/wake.json" || return
  else
    response=$(slp) || return
    printf 'Wake status from Velocity: %s\n' "$response"
    wait_until 20 'wake-on-ping sets desired state Running' running_requested || return
  fi
  wait_until 300 'restored survival Ready' server_ready || return
  printf 'Survival wake via %s to Ready took %ss\n' "$wake_method" "$((SECONDS - start))"
  new_uid=$(k get pod "$server" -o jsonpath='{.metadata.uid}') || return
  [[ -n "$new_uid" && "$new_uid" != "$original_uid" ]] || return
  restored=$(k exec "$server" -- cat /data/e2e-marker) || return
  [[ "$restored" == "$marker" ]] || return
  printf 'Verified restored /data marker in new pod %s\n' "$new_uid"
  wait_until 5 'Restoring phase in API watch' seen_phase Restoring "$previous_lines" || return
  wait_until 30 'restored Velocity status MOTD' ready_motd || return
  resources survival-wake
}

retirement_confirmed() {
  k get minecraftserver "$server" -o json | jq -e '.metadata.generation as $generation |
    any(.status.conditions[]?; .type == "RetirementConfirmed" and .status == "True" and .observedGeneration == $generation)' \
    >/dev/null
}

running_requested() {
  [[ "$(k get minecraftserver "$server" -o jsonpath='{.spec.lifecycle.desiredState}')" == Running ]]
}

fleet() {
  local first old_uid backfill new_uid start
  k patch serverfleet lobby --type merge -p "$lobby_spec" || return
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
}

delete_survival() {
  local start=$SECONDS
  cli servers delete "$server" >"$artifacts/delete.json" || return
  wait_until 300 'survival MinecraftServer and pod deleted' resource_gone "$server" || return
  wait_until 180 'durable snapshot cleanup completion' snapshot_cleanup_done || return
  mc ls --recursive --versions --json test/nexus >"$artifacts/purge-objects.jsonl" || return
  jq -es --arg prefix "servers/$server/" 'all(.[];
    .status == "success" and (.key | startswith($prefix) | not))' "$artifacts/purge-objects.jsonl" >/dev/null || return
  printf 'Survival world and all object versions deleted in %ss\n' "$((SECONDS - start))"
  resources survival-deleted
}

snapshot_cleanup_done() {
  [[ "$(sql "SELECT group_id FROM snapshot_cleanups WHERE id = '$server'")" == done ]]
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

# Shared scenario helpers use the live cluster and the same control-plane client.
source "$e2e/hosting.sh"
source "$e2e/network.sh"

admin_token=$("$state/nexusctl" tokens mint -role admin -id e2e -ttl 1h -key "$state/jwt.pem")
scenario 'Helm in-cluster endpoint hook' helm test nexus --namespace "$namespace" --timeout 120s || true
scenario 'A platform, broker buckets and warm fleets' platform || exit 1
scenario 'B create survival, ResolveHost and Velocity MOTD' create_survival || true
if [[ "${survival_seeded:-0}" == 1 ]]; then
  scenario 'C idle hibernation, final receipt and pod removal' hibernate || true
  if [[ "${survival_hibernated:-0}" == 1 ]]; then
    if scenario 'D wake, restore marker and Velocity MOTD' wake; then
      scenario 'H install catalog plugin and restore a pinned world backup' hosting || true
    fi
  else
    printf 'SKIP D wake (server did not reach Hibernated)\n'
  fi
else
  printf 'SKIP C idle hibernation and D wake (server did not reach Ready with the marker)\n'
fi
if [[ -n "${server:-}" ]]; then
  scenario 'D2 delete survival world and purge snapshots' delete_survival || exit 1
fi
scenario 'E lobby backfill' fleet || true
scenario 'F headless client joins the lobby through Velocity' "$e2e/bot.sh" || true
scenario 'I fleet match reaches progression and pays each wallet once' match || true
pause_fleet fightclub-solo
scenario 'J two-player cup provisions a private arena' tournament || true
scenario 'K Helm image tag upgrade and client continuity' upgrade || true
pause_fleet lobby
scenario 'G official SkyBlock, occupied online backup, session rewards and restart' realm || true
printf 'E2E checks finished in %ss\n' "$((SECONDS - started))"
exit "$failed"

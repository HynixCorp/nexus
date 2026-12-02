#!/usr/bin/env bash
# shellcheck shell=bash

bots="$root/tools/bots/build/install/bots/bin/bots"

bot_uuid() {
  python3 - "$1" <<'PY'
import hashlib
import sys
import uuid

print(uuid.UUID(bytes=hashlib.md5(f"OfflinePlayer:{sys.argv[1]}".encode()).digest(), version=3))
PY
}

leaderboard() {
  rpc ProgressionService/GetProgressionLeaderboard "$(jq -cn --arg game "$1" --arg stat "$2" \
    '{period:"PROGRESSION_PERIOD_ALL_TIME",metric:"PROGRESSION_METRIC_STAT",gameType:$game, statKey:$stat}')"
}

wallet_coins() {
  rpc EconomyService/GetWallet "$(jq -cn --arg player "$1" '{playerUuid:$player}')" |
    jq -er '(.wallet.coins // "0") | tonumber'
}

match() {
  local first second first_balance second_balance match_server
  first=$(bot_uuid NexusBot01) || return
  second=$(bot_uuid NexusBot02) || return
  first_balance=$(wallet_coins "$first") || return
  second_balance=$(wallet_coins "$second") || return
  k patch serverfleet fightclub-solo --type merge -p "$fightclub_spec" || return
  warm_fleet fightclub-solo 1 || return
  match_server=$(check_fleet_member fightclub-solo) || return
  resources live-match-ready
  "$bots" scenario e2e-fleet-match --host 127.0.0.1 --bots 2 --script "$e2e/fleet-match.scenario" \
    --report "$artifacts/fleet-match-bots.json" || return
  wait_until 60 'verified FightClub result in stats, progression and economy' \
    match_credited "$match_server" "$first" "$second" "$first_balance" "$second_balance"
}

match_credited() {
  local id=$1 first=$2 second=$3 first_balance=$4 second_balance=$5
  local result result_id winner board accounts award player baseline
  result=$(sql "SELECT document FROM match_results WHERE group_id = 'fightclub' AND document->>'server_id' = '$id'") || return
  [[ -n "$result" ]] || return 1
  jq -es --arg first "$first" --arg second "$second" '
    length == 1 and (.[0] | (.server_id | startswith("fightclub-solo-")) and
    (.result | .mode == "solo" and .duration_seconds >= 30 and
      ([.participants[].uuid] | sort) == ([$first,$second] | sort) and (.winners | length) == 1))' \
    <<<"$result" >/dev/null || return
  printf '%s\n' "$result" >"$artifacts/fleet-match-result.json"
  result_id=$(jq -er '.result.result_id' <<<"$result") || return
  [[ "$result_id" =~ ^[0-9a-f-]{36}$ ]] || return
  winner=$(jq -er '.result.winners[0].uuid' <<<"$result") || return
  board=$(leaderboard fightclub games_played) || return
  jq -e --arg first "$first" --arg second "$second" '
    ([.entries[] | select((.value | tonumber) == 1) | .player.uuid] | sort) == ([$first,$second] | sort)' \
    <<<"$board" >/dev/null || return
  printf '%s\n' "$board" >"$artifacts/fleet-match-progression.json"
  accounts=$(sql "SELECT player_uuid::text, count(*), sum(coins) FROM economy_journal
    WHERE operation_key = 'match:$id:$result_id' GROUP BY player_uuid ORDER BY player_uuid") || return
  for player in "$first" "$second"; do
    award=15
    if [[ "$player" == "$winner" ]]; then award=35; fi
    baseline=$first_balance
    if [[ "$player" == "$second" ]]; then baseline=$second_balance; fi
    grep -Fx "$player|1|$award" <<<"$accounts" >/dev/null || return
    [[ "$(wallet_coins "$player")" == "$((baseline + award))" ]] || return
  done
  printf '%s\n' "$accounts" | tee "$artifacts/fleet-match-payouts.tsv"
  printf 'Verified FightClub result %s on %s and one payout per wallet\n' "$result_id" "$id"
}

tournament() {
  local cup first second rules data player match_id arena
  : >"$artifacts/tournament-entries.jsonl"
  cup="e2e-$(openssl rand -hex 4)" || return
  first=$(bot_uuid NexusBot01) || return
  second=$(bot_uuid NexusBot02) || return
  rules=$(python3 - <<'PY'
from datetime import datetime, timedelta, timezone
import json

now = datetime.now(timezone.utc)
def stamp(seconds):
    return (now + timedelta(seconds=seconds)).isoformat(timespec="seconds").replace("+00:00", "Z")

print(json.dumps(dict(
    name="Kubernetes Duels Cup", game="duels", mode="casual",
    format="TOURNAMENT_FORMAT_SINGLE_ELIMINATION", bestOf=1, teamSize=1, maxEntries=2,
    signupOpensAt=stamp(-10), checkInOpensAt=stamp(15), startsAt=stamp(40),
)))
PY
  ) || return
  data=$(jq -cn --arg cup "$cup" --argjson rules "$rules" '{tournamentId:$cup,rules:$rules}') || return
  rpc TournamentService/CreateTournament "$data" >"$artifacts/tournament-created.json" || return
  for player in "$first" "$second"; do
    data=$(jq -cn --arg cup "$cup" --arg player "$player" '{tournamentId:$cup,playerUuid:$player}') || return
    rpc TournamentService/EnterTournament "$data" >>"$artifacts/tournament-entries.jsonl" || return
    printf '\n' >>"$artifacts/tournament-entries.jsonl"
  done
  wait_until 25 'cup check-in window' cup_status "$cup" TOURNAMENT_STATUS_CHECK_IN || return
  for player in "$first" "$second"; do
    data=$(jq -cn --arg cup "$cup" --arg player "$player" '{tournamentId:$cup,playerUuid:$player}') || return
    rpc TournamentService/CheckInTournament "$data" | jq -e '.entry.checkedIn' || return
  done
  wait_until 250 'cup bracket and ready arena' cup_ready "$cup" || return
  match_id=$(jq -er '.tournament.matches[0].id' "$artifacts/tournament.json") || return
  arena=$(k get minecraftservers -o json | jq -er --arg prefix "cup-$cup-$match_id-" \
    '[.items[] | select(.metadata.name | startswith($prefix))] | select(length == 1) | first') || return
  printf '%s\n' "$arena" >"$artifacts/tournament-arena.json"
  jq -e --arg first "$first" --arg second "$second" '
    .metadata.name as $name | .status.phase == "Ready" and
    (.spec | .templateRef == "duels" and .maxPlayers == 2 and (.fleet // "") == "" and
      (.settings | .["tournament.arena"] == $name and .["game.mode"] == "casual" and
        ([.["tournament.first"], .["tournament.second"]] | sort) == ([$first,$second] | sort)))' \
    <<<"$arena" >/dev/null || return
  arena=$(jq -er '.metadata.name' <<<"$arena") || return
  pod_ready "$arena" || return
  printf 'Cup %s provisioned two-player arena %s\n' "$cup" "$arena"
  # Entrants intentionally do not join. Check no-show retirement before reserving
  # the node budget for the later upgrade and realm scenarios.
  wait_until 180 'no-show arena and pod removed' resource_gone "$arena"
}

cup_status() {
  rpc TournamentService/GetTournament "$(jq -cn --arg cup "$1" '{tournamentId:$cup}')" \
    >"$artifacts/tournament.json" || return
  jq -e --arg status "$2" '.tournament.status == $status' "$artifacts/tournament.json" >/dev/null
}

cup_ready() {
  cup_status "$1" TOURNAMENT_STATUS_RUNNING &&
    jq -e '.tournament | (.entries | length == 2 and all(.[]; .checkedIn)) and
      (.matches | length == 1 and first.status == "TOURNAMENT_MATCH_STATUS_READY")' \
      "$artifacts/tournament.json" >/dev/null
}

resource_gone() {
  local objects
  objects=$(k get "minecraftserver/$1" "pod/$1" --ignore-not-found -o name) || return
  [[ -z "$objects" ]]
}

bot_step_seen() {
  grep -qF "$2" "$1"
}

upgrade() {
  local component image pid old_proxy old_cp deployment lobby lobby_uid start rollout_seconds
  local report="$artifacts/upgrade-bot.json"
  local log="$artifacts/upgrade-bot.log" images=()
  check_disk || return
  for component in controlplane operator paper velocity; do
    image="nexus.local/nexus-$component"
    docker image tag "$image:$tag" "$image:$tag-upgrade" || return
    images+=("$image:$tag-upgrade")
  done
  k3d image import --mode direct --cluster "$cluster" "${images[@]}" || return
  check_disk || return
  old_proxy=$(k get deploy nexus-proxy -o jsonpath='{.metadata.annotations.deployment\.kubernetes\.io/revision}') || return
  old_cp=$(k get deploy nexus-controlplane -o jsonpath='{.metadata.annotations.deployment\.kubernetes\.io/revision}') || return
  lobby=$(check_fleet_member lobby) || return
  lobby_uid=$(k get pod "$lobby" -o jsonpath='{.metadata.uid}') || return
  "$bots" scenario e2e-upgrade --host 127.0.0.1 --bots 1 --script "$e2e/upgrade-bot.scenario" \
    --report "$report" >"$log" 2>&1 &
  pid=$!
  pids+=("$pid")
  wait_until 60 'the rollout witness is playing on the lobby' bot_step_seen "$log" 'PASS wait 15 chat' || return
  start=$SECONDS
  # Keep the lobby image fixed so the probe isolates the edge and control-plane rollout.
  helm_release "$tag-upgrade" --set-string "serverTemplates.lobby.spec.image=nexus.local/nexus-paper:$tag" \
    >"$artifacts/upgrade-helm.log" 2>&1 || { cat "$artifacts/upgrade-helm.log"; return 1; }
  for deployment in nexus-controlplane nexus-proxy; do
    k rollout status "deployment/$deployment" --timeout=120s || return
    k get deploy "$deployment" -o json >"$artifacts/upgrade-$deployment.json" || return
  done
  jq -e --arg old "$old_proxy" --arg tag ":$tag-upgrade" '
    .metadata.annotations["deployment.kubernetes.io/revision"] != $old and
    (.spec.template.spec.containers[0].image | endswith($tag))' "$artifacts/upgrade-nexus-proxy.json" >/dev/null || return
  jq -e --arg old "$old_cp" --arg tag ":$tag-upgrade" '
    .metadata.annotations["deployment.kubernetes.io/revision"] != $old and
    (.spec.template.spec.containers[0].image | endswith($tag))' "$artifacts/upgrade-nexus-controlplane.json" >/dev/null || return
  [[ "$(k get pod "$lobby" -o jsonpath='{.metadata.uid}')" == "$lobby_uid" ]] || return
  printf '%s\n' "$tag-upgrade" >"$state/current-release-tag"
  rollout_seconds=$((SECONDS - start))
  if wait "$pid"; then
    if (( rollout_seconds >= 170 )); then
      printf 'Rollout exceeded the continuity observation window (%ss)\n' "$rollout_seconds" >&2
      return 1
    fi
    printf 'Existing bot stayed connected through the rollout\n'
  else
    jq -e 'any(.tests[]?; .status == "FAIL" and .action == "pause 60" and (.evidence | contains("disconnected:")))' \
      "$report" >/dev/null || { cat "$log"; return 1; }
    printf 'OBSERVED K Velocity disconnected the existing bot during the rollout\n'
    sed -n '/^FAIL /p' "$log"
  fi
  NEXUS_E2E_BOT_LABEL=upgrade-reconnect "$e2e/bot.sh"
}

realm_exists() {
  cli realms status skyblock-1 >"$artifacts/realm.json" || return
  jq -e '.server | .templateId == "skyblock" and .slug == "skyblock-1" and
    (.tags | index("official-realm")) != null' "$artifacts/realm.json" >/dev/null
}

realm() {
  local server hostname old_uid marker pre_snapshot key pid release player baseline
  local report="$artifacts/realm-bot.json"
  local log="$artifacts/realm-bot.log"
  release=$tag
  if [[ -s "$state/current-release-tag" ]]; then release=$(cat "$state/current-release-tag"); fi
  control || return
  player=$(bot_uuid NexusBot01) || return
  baseline=$(wallet_coins "$player") || return
  helm_release "$release" -f "$e2e/values-realms.yaml" >"$artifacts/realm-helm.log" 2>&1 ||
    { cat "$artifacts/realm-helm.log"; return 1; }
  wait_until 120 'declarative SkyBlock realm visible in the server directory' realm_exists || return
  server=$(jq -er '.server.id' "$artifacts/realm.json") || return
  hostname=$(jq -er '.server.hostnames[] | select(. == "skyblock-1.play.localhost")' "$artifacts/realm.json") || return
  wait_until 300 'SkyBlock realm ready' server_ready || return
  old_uid=$(k get pod "$server" -o jsonpath='{.metadata.uid}') || return
  # JVM-only hosts entry keeps the dedicated hostname in the Velocity handshake
  # without changing macOS DNS or /etc/hosts.
  printf '127.0.0.1 localhost %s\n' "$hostname" >"$state/bot-hosts"
  JDK_JAVA_OPTIONS="${JDK_JAVA_OPTIONS:-} -Djdk.net.hosts.file=$state/bot-hosts" \
    "$bots" scenario e2e-realm --host "$hostname" --bots 1 --script "$e2e/realm.scenario" \
    --report "$report" >"$log" 2>&1 &
  pid=$!
  pids+=("$pid")
  wait_until 90 'SkyBlock bot present in the MinecraftServer heartbeat' realm_occupied "$server" || return
  pre_snapshot=$(mc cat "test/nexus/servers/$server/latest.json" 2>/dev/null | jq -r '.key') || pre_snapshot=
  marker="Online SkyBlock snapshot $old_uid"
  k exec "$server" -- sh -c 'printf "%s\n" "$1" > /data/e2e-realm-marker' sh "$marker" || return
  wait_until 120 'periodic receipt and agent backup commit with a bot online' \
    realm_online_snapshot "$server" "$old_uid" "$pre_snapshot" || { cat "$log"; return 1; }
  kill -0 "$pid" 2>/dev/null || { cat "$log"; return 1; }
  key=$(jq -er '.key' "$artifacts/realm-periodic.json") || return
  printf 'SkyBlock committed online backup %s on pod %s while occupied\n' "$key" "$old_uid"
  wait "$pid" || { cat "$log"; return 1; }
  wait_until 60 'SkyBlock session reaches progression and credits exactly one payout' \
    realm_credit "$player" "$server" "$((baseline + 7))" || return
  cli servers stop "$server" >"$artifacts/realm-stop.json" || return
  wait_until 180 'realm stopped and reached confirmed retirement' realm_stopped || return
  cli servers start "$server" >"$artifacts/realm-start.json" || return
  wait_until 300 'replacement realm ready' server_ready || return
  [[ "$(k get pod "$server" -o jsonpath='{.metadata.uid}')" != "$old_uid" ]] || return
  [[ "$(k exec "$server" -- cat /data/e2e-realm-marker)" == "$marker" ]] || return
  realm_exists || return
  jq -e --arg id "$server" '.server.id == $id' "$artifacts/realm.json" >/dev/null || return
  JDK_JAVA_OPTIONS="${JDK_JAVA_OPTIONS:-} -Djdk.net.hosts.file=$state/bot-hosts" \
    "$bots" scenario e2e-realm-rejoin --host "$hostname" --bots 1 --script "$e2e/realm-rejoin.scenario" \
    --report "$artifacts/realm-rejoin.json"
}

realm_occupied() {
  k get minecraftserver "$1" -o json | jq -e '.status.phase == "Ready" and .status.players == 1' >/dev/null
}

realm_online_snapshot() {
  local id=$1 uid=$2 before=$3 key
  realm_occupied "$id" || return
  mc cat "test/nexus/servers/$id/latest.json" >"$artifacts/realm-periodic.json" 2>/dev/null || return
  key=$(jq -er --arg uid "$uid" --arg before "$before" '
    select(.kind == "periodic" and .pod_uid == $uid and .key != $before and .size > 0) | .key' \
    "$artifacts/realm-periodic.json") || return
  k logs "$id" >"$artifacts/realm-paper.log" || return
  jq -Rse --arg key "$key" 'split("\n") |
    any(.[] | fromjson?; .msg == "snapshot committed" and .operation == "backup" and .key == $key)' \
    "$artifacts/realm-paper.log" >/dev/null &&
    realm_occupied "$id"
}

realm_credit() {
  local player=$1 id=$2 expected=$3 ledger board
  board=$(leaderboard skyblock blocks_placed) || return
  jq -e --arg player "$player" 'any(.entries[]; .player.uuid == $player and (.value | tonumber) > 0)' \
    <<<"$board" >/dev/null || return
  printf '%s\n' "$board" >"$artifacts/realm-progression.json"
  ledger=$(sql "SELECT count(*), sum(coins) FROM economy_journal
    WHERE actor = 'session:$id' AND player_uuid = '$player'") || return
  [[ "$ledger" == '1|7' ]] || return
  [[ "$(wallet_coins "$player")" == "$expected" ]] || return
  sql "SELECT id, document FROM session_receipts WHERE id LIKE 'report:$id:%'" >"$artifacts/realm-session-receipts.tsv" || return
  [[ -s "$artifacts/realm-session-receipts.tsv" ]] || return
  printf '%s\n' "$ledger" | tee "$artifacts/realm-session-payout.tsv"
}

realm_stopped() {
  has_phase Hibernated && retirement_confirmed
}

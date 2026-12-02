#!/usr/bin/env bash
# shellcheck shell=bash

hosting_rpc() {
  local request
  request=$(jq -cn --arg id "$server" --arg actor "$actor" --argjson extra "${2:-"{}"}" \
    '{id:$id,actorUuid:$actor} + $extra') || return
  rpc "HostingService/$1" "$request"
}

hosting_job() {
  local id=$1 name=$2 deadline=$((SECONDS + 240)) reply phase previous=
  while (( SECONDS < deadline )); do
    reply=$(hosting_rpc GetHosting) || return
    phase=$(jq -r --arg id "$id" 'select(.job.id == $id) | .job.phase' <<<"$reply") || return
    if [[ "$phase" != "$previous" ]]; then
      printf '%s %s %s\n' "$name" "$id" "$phase" | tee -a "$artifacts/hosting-phases.log"
      previous=$phase
    fi
    case "$phase" in
      HOSTING_JOB_PHASE_COMPLETE)
        jq -e '(.job.error // "") == ""' <<<"$reply" >/dev/null || { printf '%s\n' "$reply"; return 1; }
        return 0 ;;
      HOSTING_JOB_PHASE_FAILED)
        printf '%s\n' "$reply"
        return 1 ;;
    esac
    sleep 1
  done
  printf 'Timed out waiting for hosting job %s (%s)\n' "$id" "$name" >&2
  return 1
}

hosting_cycle() {
  local action=$1 point=${2:-} previous_uid job request reply before retirement_id new_uid
  previous_uid=$(k get pod "$server" -o jsonpath='{.metadata.uid}') || return
  before=$(awk 'END {print NR}' "$trace") || return
  request=$(jq -cn --arg action "HOSTING_SNAPSHOT_ACTION_$action" --arg point "$point" \
    '{action:$action,snapshotId:$point}') || return
  reply=$(hosting_rpc ChangeHostingSnapshot "$request") || { printf '%s\n' "$reply"; return 1; }
  printf '%s\n' "$reply" >"$artifacts/hosting-$action.json"
  job=$(jq -er '.job | select(.phase == "HOSTING_JOB_PHASE_STOPPING") | .id' <<<"$reply") || return
  hosting_job "$job" "$action" || return
  retirement_id=$(awk -F'|' -v start="$before" 'NR > start && $1 == "Hibernating" && $2 != "" {print $2; exit}' "$trace") || return
  [[ -n "$retirement_id" ]] || return
  wait_until 10 "$action retirement confirmed for the retiring generation" \
    confirmed_after "$before" || return
  server_ready || return
  new_uid=$(k get pod "$server" -o jsonpath='{.metadata.uid}') || return
  [[ -n "$new_uid" && "$new_uid" != "$previous_uid" ]] || return

  # The manual point pins the first final save. The rollback pointer pins the
  # final save made immediately before restoration.
  local pin=$job
  if [[ "$action" == RESTORE ]]; then pin=rollback; fi
  mc cat "test/nexus/servers/$server/points/$pin.json" >"$artifacts/hosting-$action-point.json" || return
  local key
  key=$(jq -er '.key' "$artifacts/hosting-$action-point.json") || return
  mc cat "test/nexus/$key.json" >"$artifacts/hosting-$action-retirement.json" || return
  jq -e --arg uid "$previous_uid" --arg rid "$retirement_id" \
    '.kind == "final" and .pod_uid == $uid and .retirement_id == $rid' \
    "$artifacts/hosting-$action-retirement.json" >/dev/null || return
  printf 'Verified %s retirement %s for pod %s and replacement %s\n' "$action" "$retirement_id" "$previous_uid" "$new_uid"
  hosting_job_id=$job
}

confirmed_after() {
  awk -F'|' -v start="$1" 'NR > start && $1 == "Hibernated" && $4 == "True" && $3 == $5 {found=1} END {exit !found}' "$trace"
}

hosting() {
  local point version digest selection actual expected
  : >"$artifacts/hosting-phases.log"
  hosting_rpc GetHosting >"$artifacts/hosting-catalog.json" || return
  selection=$(jq -cer '.plugins[] | select(.id == "patpat" and .available) | .releases[0]' \
    "$artifacts/hosting-catalog.json") || return
  version=$(jq -er '.version' <<<"$selection") || return
  expected=$(jq -er '.sha256' <<<"$selection") || return
  hosting_rpc SetHostedPlugin "$(jq -cn --arg version "$version" '{pluginId:"patpat",version:$version}')" \
    >"$artifacts/hosting-plugin-selection.json" || return
  hosting_cycle CREATE_POINT || return
  point=$hosting_job_id
  hosting_rpc GetHosting >"$artifacts/hosting-active.json" || return
  jq -e --arg version "$version" \
    'any(.plugins[]; .id == "patpat" and .desiredVersion == $version and .activeVersion == $version and (.error // "") == "")' \
    "$artifacts/hosting-active.json" >/dev/null || return
  digest=$(k exec "$server" -- sha256sum /data/plugins/nexus-owner-patpat.jar) || return
  [[ "${digest%% *}" == "$expected" ]] || return
  k logs "$server" >"$artifacts/hosting-plugin-paper.log" || return
  grep -Ei 'Enabling PatPat' "$artifacts/hosting-plugin-paper.log" || return
  hosting_rpc ListHostingSnapshots >"$artifacts/hosting-points.json" || return
  jq -e --arg id "$point" 'any(.snapshots[]; .id == $id and .restorePoint and .restorable)' \
    "$artifacts/hosting-points.json" >/dev/null || return

  k exec "$server" -- sh -c 'printf "post-restore-point\n" > /data/e2e-marker' || return
  hosting_cycle RESTORE "$point" || return
  actual=$(k exec "$server" -- cat /data/e2e-marker) || return
  [[ "$actual" == "$marker" ]] || return
  mc cat "test/nexus/servers/$server/latest.json" >"$artifacts/hosting-restored.json" || return
  jq -e --arg id "$hosting_job_id" '.hosting_operation == $id' "$artifacts/hosting-restored.json" >/dev/null
}

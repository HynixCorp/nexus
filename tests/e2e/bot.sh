#!/usr/bin/env bash
# Optional scenario F: a headless offline client joins through the cluster's Velocity edge.
# The Velocity image enforces online-mode, so this temporarily overrides the proxy Deployment's
# command to start from an offline-mode copy of velocity.toml, then rolls the override back.
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

require kubectl jq
load_state
[[ -s "$KUBECONFIG" ]] || die "Run up.sh before bot.sh."
bots="$root/tools/bots/build/install/bots/bin/bots"
if [[ ! -x "$bots" ]]; then
  (cd "$root" && ./gradlew --no-daemon --max-workers=2 --console=plain :tools:bots:installDist)
fi
exec > >(tee "$artifacts/bot.log") 2>&1

restore() {
  k logs deployment/nexus-proxy --tail=300 >"$artifacts/bot-proxy.log" 2>&1 || true
  k rollout undo deployment/nexus-proxy >/dev/null 2>&1 || true
  k rollout status deployment/nexus-proxy --timeout=180s >/dev/null 2>&1 || true
}
trap restore EXIT

offline='cp /opt/nexus/velocity.toml velocity.toml &&
sed -i -e "s/^online-mode = true/online-mode = false/" -e "s/^force-key-authentication = true/force-key-authentication = false/" velocity.toml &&
exec /usr/local/bin/nexus-velocity'
patch=$(jq -cn --arg script "$offline" \
  '{spec:{template:{spec:{containers:[{name:"velocity",command:["/bin/sh","-c",$script]}]}}}}')
k patch deployment nexus-proxy --type strategic -p "$patch"
k rollout status deployment/nexus-proxy --timeout=240s
k wait --for=condition=Ready pod -l "nexus.jcedeno.us/fleet=lobby" --timeout=300s
started=$SECONDS
# The ServiceLB endpoint and Velocity's registry can lag the rollout briefly; allow a few attempts.
for attempt in 1 2 3; do
  if "$bots" scenario e2e-bot-join --host 127.0.0.1 --port 25565 --bots 1 \
      --script "$e2e/bot-join.scenario" --report "$artifacts/bot-report.json"; then
    printf 'PASS F headless client joined a managed lobby through Velocity (attempt %s, %ss)\n' \
      "$attempt" "$((SECONDS - started))"
    exit 0
  fi
  sleep 15
done
printf 'FAIL F headless client could not join through Velocity; see %s\n' "$artifacts/bot-proxy.log"
exit 1

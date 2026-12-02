#!/usr/bin/env bash
# Optional scenario F: a headless offline client joins through the cluster's Velocity edge.
# The test chart enables Velocity's supported offline mode.
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

require kubectl
load_state
[[ -s "$KUBECONFIG" ]] || die "Run up.sh before bot.sh."
label="${NEXUS_E2E_BOT_LABEL:-bot}"
[[ "$label" =~ ^[a-z0-9-]+$ ]] || die "Invalid bot artifact label."
bots="$root/tools/bots/build/install/bots/bin/bots"
if [[ ! -x "$bots" ]]; then
  (cd "$root" && ./gradlew --no-daemon --max-workers=2 --console=plain :tools:bots:installDist)
fi
exec > >(tee "$artifacts/$label.log") 2>&1

capture_logs() {
  k logs deployment/nexus-proxy --tail=300 >"$artifacts/$label-proxy.log" 2>&1 || true
}
trap capture_logs EXIT

k rollout status deployment/nexus-proxy --timeout=240s
k wait --for=condition=Ready pod -l "nexus.jcedeno.us/fleet=lobby" --timeout=300s
started=$SECONDS
# Velocity's registry can lag lobby readiness briefly; allow a few attempts.
for attempt in 1 2 3; do
  if "$bots" scenario e2e-bot-join --host 127.0.0.1 --port 25565 --bots 1 \
      --script "$e2e/bot-join.scenario" --report "$artifacts/$label-report.json"; then
    printf 'Headless client joined a managed lobby through Velocity (attempt %s, %ss)\n' \
      "$attempt" "$((SECONDS - started))"
    exit 0
  fi
  if (( attempt < 3 )); then sleep 5; fi
done
printf 'Headless client could not join through Velocity; see %s\n' "$artifacts/$label-proxy.log"
exit 1

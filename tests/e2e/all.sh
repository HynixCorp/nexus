#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

[[ ! -e "$state/tag" ]] || die "An E2E stack is already recorded. Run down.sh before starting the full suite."

cleanup() {
  local result=$?
  trap - EXIT
  "$e2e/down.sh" || result=1
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

"$e2e/up.sh"
"$e2e/run.sh"

#!/bin/sh
set -eu

project=$1
version=$2
build=$3
destination=$4
user_agent='Nexus/0.1 (https://github.com/InfinityZ25/nexus)'

case "$build" in
    ''|*[!0-9]*) echo "A numeric $project build is required" >&2; exit 1 ;;
esac

fetch() {
    curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
        --connect-timeout 15 --max-time 180 --retry 3 --user-agent "$user_agent" "$@"
}

metadata=$(fetch "https://fill.papermc.io/v3/projects/$project/versions/$version/builds/$build")
url=$(printf '%s' "$metadata" | jq -er --argjson build "$build" '
    select(.id == $build) | .downloads["server:default"].url | strings')
sha=$(printf '%s' "$metadata" | jq -er '
    .downloads["server:default"].checksums.sha256 | select(test("^[a-f0-9]{64}$"))')

case "$url" in
    "https://fill-data.papermc.io/v1/objects/$sha/"*) ;;
    *) echo "Unexpected $project download URL" >&2; exit 1 ;;
esac

fetch "$url" --output "$destination"
printf '%s  %s\n' "$sha" "$destination" | sha256sum -c -

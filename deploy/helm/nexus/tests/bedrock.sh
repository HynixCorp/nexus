#!/bin/sh
set -eu

chart=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
render() { helm template bedrock-test "$chart" --show-only templates/proxy.yaml "$@"; }
contains() { printf '%s\n' "$1" | grep -Fq -- "$2"; }

disabled=$(render)
contains "$disabled" 'containerPort: 25565'
if contains "$disabled" 'bedrock-game' || contains "$disabled" '/run/nexus/floodgate'; then
    echo 'Disabled Bedrock unexpectedly rendered ports or credentials' >&2
    exit 1
fi

enabled=$(render --set bedrock.enabled=true --set bedrock.port=19133 --set bedrock.existingSecret=shared-floodgate)
contains "$enabled" 'name: bedrock-test-proxy-bedrock'
contains "$enabled" 'port: 19133, targetPort: bedrock-game, protocol: UDP'
contains "$enabled" 'port: 19133, targetPort: bedrock-signal, protocol: TCP'
contains "$enabled" 'externalTrafficPolicy: Local'
contains "$enabled" 'sessionAffinity: ClientIP'
contains "$enabled" 'secretName: "shared-floodgate"'
contains "$enabled" 'mountPath: /run/nexus/floodgate, readOnly: true'
contains "$enabled" 'value: "19133"'

hosted=$(render --set bedrock.enabled=true --set proxy.kind=DaemonSet --set proxy.hostPort=true)
contains "$hosted" 'hostPort: 19132'
contains "$hosted" 'hostPort: 25565'

if render --set bedrock.enabled=true --set proxy.onlineMode=false >/dev/null 2>&1; then
    echo 'Bedrock crossplay unexpectedly rendered with Java authentication disabled' >&2
    exit 1
fi
if render --set bedrock.enabled=true --set bedrock.port=25565 >/dev/null 2>&1; then
    echo 'Bedrock crossplay unexpectedly rendered on the Java port' >&2
    exit 1
fi
printf '%s\n' 'Bedrock chart rendering passed.'

#!/bin/sh
set -eu

port=${NEXUS_BEDROCK_PORT:-19132}
prefix=${NEXUS_BEDROCK_PREFIX:-.}
key=${NEXUS_FLOODGATE_KEY_FILE:-/run/nexus/floodgate/key.pem}
advertise=${NEXUS_BEDROCK_ADVERTISE_ADDRESSES:-}

if [ "${NEXUS_VELOCITY_ONLINE_MODE:-true}" != true ] || ! grep -Eq '^online-mode[[:space:]]*=[[:space:]]*true([[:space:]]|$)' velocity.toml; then
    echo 'Bedrock crossplay requires Velocity online mode' >&2
    exit 1
fi
case "$port" in
    ''|0*|??????*|*[!0-9]*) echo 'NEXUS_BEDROCK_PORT must be a decimal port number' >&2; exit 1 ;;
esac
if [ "$port" -lt 1024 ] || [ "$port" -gt 65535 ] || [ "$port" -eq 25565 ] || [ "$port" -eq 9090 ]; then
    echo 'NEXUS_BEDROCK_PORT must be 1024–65535 and distinct from the Java and metrics ports' >&2
    exit 1
fi
case "$prefix" in
    .|+|~|!) ;;
    *) echo 'NEXUS_BEDROCK_PREFIX must be one of . + ~ !' >&2; exit 1 ;;
esac
case "$advertise" in
    *[!a-zA-Z0-9.,:\[\]-]*) echo 'NEXUS_BEDROCK_ADVERTISE_ADDRESSES must be a comma-separated address list' >&2; exit 1 ;;
esac
if [ ! -r "$key" ] || [ "$(wc -c < "$key")" -ne 16 ]; then
    echo 'Set the Floodgate Secret key.pem to 16 raw random bytes' >&2
    exit 1
fi

umask 077
mkdir -p plugins/Geyser-Velocity plugins/floodgate
install -m 0400 "$key" plugins/floodgate/key.pem.new
mv -f plugins/floodgate/key.pem.new plugins/floodgate/key.pem
cat > plugins/floodgate/config.yml <<EOF
key-file-name: key.pem
username-prefix: '$prefix'
replace-spaces: true
send-floodgate-data: false
player-link:
  enabled: true
  enable-own-linking: false
  enable-global-linking: true
metrics:
  enabled: false
config-version: 3
EOF
cat > plugins/Geyser-Velocity/config.yml <<EOF
config-version: 12
bedrock:
  address: 0.0.0.0
  port: $port
  transport: nethernet
java:
  auth-type: floodgate
  forward-hostname: true
EOF

ln -sfnT /opt/nexus/geyser.jar plugins/nexus-geyser.jar
ln -sfnT /opt/nexus/floodgate.jar plugins/nexus-floodgate.jar

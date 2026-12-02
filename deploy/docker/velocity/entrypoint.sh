#!/bin/sh
set -eu

: "${NEXUS_VELOCITY_SECRET:?Set the same NEXUS_VELOCITY_SECRET on Velocity and Paper}"
newline='
'
carriage_return=$(printf '\r')
case "$NEXUS_VELOCITY_SECRET" in
    [[:space:]]*|*[[:space:]]|*"$newline"*|*"$carriage_return"*)
        echo "NEXUS_VELOCITY_SECRET must be one line without surrounding whitespace" >&2
        exit 1 ;;
esac

umask 077
if [ ! -e velocity.toml ]; then
    cp /opt/nexus/velocity.toml velocity.toml
fi
# Development only: NEXUS_VELOCITY_ONLINE_MODE=false lets offline (headless) clients join a local cluster.
case "${NEXUS_VELOCITY_ONLINE_MODE:-true}" in
    true) ;;
    false)
        echo "WARNING: NEXUS_VELOCITY_ONLINE_MODE=false disables Mojang authentication; never use this in production" >&2
        tmp=$(mktemp velocity.toml.XXXXXX)
        sed -e 's/^online-mode = .*/online-mode = false/' \
            -e 's/^force-key-authentication = .*/force-key-authentication = false/' velocity.toml > "$tmp"
        mv -f "$tmp" velocity.toml ;;
    *) echo "NEXUS_VELOCITY_ONLINE_MODE must be true or false" >&2; exit 1 ;;
esac
secret=$(mktemp .forwarding.secret.XXXXXX)
trap 'rm -f "$secret"' EXIT
printf '%s' "$NEXUS_VELOCITY_SECRET" > "$secret"
mv -fT "$secret" forwarding.secret
trap - EXIT
unset NEXUS_VELOCITY_SECRET VELOCITY_FORWARDING_SECRET

mkdir -p plugins
ln -sfnT /opt/nexus/nexus-proxy.jar plugins/nexus-proxy.jar
bedrock_advertise=
case "${NEXUS_BEDROCK_ENABLED:-false}" in
    true)
        /usr/local/bin/nexus-bedrock
        bedrock_advertise=${NEXUS_BEDROCK_ADVERTISE_ADDRESSES:-} ;;
    false) rm -f plugins/nexus-geyser.jar plugins/nexus-floodgate.jar ;;
    *) echo "NEXUS_BEDROCK_ENABLED must be true or false" >&2; exit 1 ;;
esac
exec java -Duser.home=/data ${bedrock_advertise:+"-DgeyserAdvertiseAddresses=$bedrock_advertise"} \
    -XX:MaxRAMPercentage=80.0 -jar /opt/nexus/velocity.jar "$@"

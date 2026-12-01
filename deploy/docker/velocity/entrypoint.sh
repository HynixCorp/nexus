#!/bin/sh
set -eu

: "${NEXUS_VELOCITY_SECRET:?Set the same NEXUS_VELOCITY_SECRET on Velocity and Paper}"
case "$NEXUS_VELOCITY_SECRET" in
    [[:space:]]*|*[[:space:]]) echo "NEXUS_VELOCITY_SECRET has surrounding whitespace" >&2; exit 1 ;;
esac

umask 077
if [ ! -e velocity.toml ]; then
    cp /opt/nexus/velocity.toml velocity.toml
fi
secret=$(mktemp .forwarding.secret.XXXXXX)
trap 'rm -f "$secret"' EXIT
printf '%s' "$NEXUS_VELOCITY_SECRET" > "$secret"
mv -fT "$secret" forwarding.secret
trap - EXIT
unset NEXUS_VELOCITY_SECRET VELOCITY_FORWARDING_SECRET

mkdir -p plugins
ln -sfnT /opt/nexus/nexus-proxy.jar plugins/nexus-proxy.jar
exec java -Duser.home=/data -XX:MaxRAMPercentage=80.0 -jar /opt/nexus/velocity.jar "$@"

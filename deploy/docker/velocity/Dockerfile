# syntax=docker/dockerfile:1
FROM --platform=$BUILDPLATFORM docker.io/library/alpine:3.23.4@sha256:5b10f432ef3da1b8d4c7eb6c487f2f5a8f096bc91145e68878dd4a5019afde11 AS artifacts
ARG VELOCITY_BUILD=45
RUN apk add --no-cache ca-certificates curl jq
COPY deploy/docker/paper-runtime/download.sh /download.sh
COPY deploy/docker/velocity/download-bedrock.sh /download-bedrock.sh
# Build hosts with a private umask produce 0600 jars. The runtime user is not their owner.
COPY --chmod=0644 build/plugins/nexus-proxy*.jar /artifacts/
RUN install -d -m 0755 /out && sh /download.sh velocity 4.3.1 "$VELOCITY_BUILD" /out/velocity.jar \
    && chmod 0644 /out/velocity.jar \
    && if [ -f /artifacts/nexus-proxy.jar ]; then set -- /artifacts/nexus-proxy.jar; \
       else set -- /artifacts/nexus-proxy-*.jar; fi \
    && { if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then echo "Expected one artifact for nexus-proxy" >&2; exit 1; fi; } \
    && install -m 0644 "$1" /out/nexus-proxy.jar
RUN sh /download-bedrock.sh /out

FROM docker.io/library/eclipse-temurin:25.0.5_8-jre-noble@sha256:23481dc33a759b79d62814ceb1ec27a0d1a84da9d7aab0609577427176fbb1b7
COPY --from=artifacts /out/ /opt/nexus/
COPY --chmod=0644 deploy/docker/velocity/velocity.toml /opt/nexus/velocity.toml
COPY --chmod=0644 deploy/docker/velocity/THIRD-PARTY-NOTICES.txt /opt/nexus/THIRD-PARTY-NOTICES.txt
COPY --chmod=0755 deploy/docker/velocity/bedrock.sh /usr/local/bin/nexus-bedrock
COPY --chmod=0755 deploy/docker/velocity/entrypoint.sh /usr/local/bin/nexus-velocity
RUN install -d -o 1000 -g 1000 -m 0750 /data
ENV HOME=/data
USER 1000:1000
# Fail the build when the runtime user cannot open the proxy, its plugin or its default config.
RUN set -eu; test -x /usr/local/bin/nexus-velocity; \
    for file in /opt/nexus/velocity.jar /opt/nexus/nexus-proxy.jar /opt/nexus/velocity.toml \
      /opt/nexus/geyser.jar /opt/nexus/floodgate.jar; do \
      if ! head -c 4 "$file" > /dev/null; then echo "UID $(id -u) cannot read $file" >&2; exit 1; fi; \
    done
WORKDIR /data
EXPOSE 25565/tcp
EXPOSE 19132/tcp 19132/udp
STOPSIGNAL SIGTERM
ENTRYPOINT ["/usr/local/bin/nexus-velocity"]

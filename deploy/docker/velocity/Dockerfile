# syntax=docker/dockerfile:1
FROM --platform=$BUILDPLATFORM docker.io/library/alpine:3.23.4@sha256:5b10f432ef3da1b8d4c7eb6c487f2f5a8f096bc91145e68878dd4a5019afde11 AS artifacts
ARG VELOCITY_BUILD=45
RUN apk add --no-cache ca-certificates curl jq
COPY deploy/docker/paper-runtime/download.sh /download.sh
COPY build/plugins/nexus-proxy*.jar /artifacts/
RUN mkdir -p /out && sh /download.sh velocity 4.3.1 "$VELOCITY_BUILD" /out/velocity.jar \
    && if [ -f /artifacts/nexus-proxy.jar ]; then set -- /artifacts/nexus-proxy.jar; \
       else set -- /artifacts/nexus-proxy-*.jar; fi \
    && { if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then echo "Expected one artifact for nexus-proxy" >&2; exit 1; fi; } \
    && cp "$1" /out/nexus-proxy.jar

FROM docker.io/library/eclipse-temurin:25.0.5_8-jre-noble@sha256:23481dc33a759b79d62814ceb1ec27a0d1a84da9d7aab0609577427176fbb1b7
COPY --from=artifacts /out/ /opt/nexus/
COPY deploy/docker/velocity/velocity.toml /opt/nexus/velocity.toml
COPY --chmod=0755 deploy/docker/velocity/entrypoint.sh /usr/local/bin/nexus-velocity
RUN install -d -o 1000 -g 1000 -m 0750 /data
ENV HOME=/data
USER 1000:1000
WORKDIR /data
EXPOSE 25565/tcp
STOPSIGNAL SIGTERM
ENTRYPOINT ["/usr/local/bin/nexus-velocity"]

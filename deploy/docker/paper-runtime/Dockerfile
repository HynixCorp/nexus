# syntax=docker/dockerfile:1
FROM --platform=$BUILDPLATFORM docker.io/library/golang:1.27.1-alpine3.23@sha256:0908ac9b9319e09d7c238aabe914e0395c51d63c4e3d0ae8c554fda9158a5769 AS agent
ARG TARGETOS
ARG TARGETARCH
ARG NEXUS_VERSION=devel
WORKDIR /src/services
COPY services/go.mod services/go.sum ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download
COPY services/api ./api
COPY services/gen ./gen
COPY services/cmd/agent ./cmd/agent
COPY services/internal/agent ./internal/agent
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH go build -mod=readonly -buildvcs=false -trimpath \
    -ldflags="-s -w -X main.version=$NEXUS_VERSION" -o /out/nexus-agent ./cmd/agent

FROM --platform=$BUILDPLATFORM docker.io/library/alpine:3.23.4@sha256:5b10f432ef3da1b8d4c7eb6c487f2f5a8f096bc91145e68878dd4a5019afde11 AS artifacts
ARG PAPER_BUILD=273
RUN apk add --no-cache ca-certificates curl jq
COPY deploy/docker/paper-runtime/download.sh /download.sh
COPY build/plugins/*.jar /artifacts/
RUN mkdir -p /out/plugins && sh /download.sh paper 26.3 "$PAPER_BUILD" /out/paper.jar \
    && for plugin in nexus-core nexus-lobby nexus-uhc nexus-meetup nexus-hungergames nexus-skywars nexus-fightclub nexus-survival; do \
         if [ -f "/artifacts/$plugin.jar" ]; then set -- "/artifacts/$plugin.jar"; \
         else set -- "/artifacts/$plugin"-*.jar; fi; \
         if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then echo "Expected one artifact for $plugin" >&2; exit 1; fi; \
         cp "$1" "/out/plugins/$plugin.jar"; \
       done

FROM docker.io/library/eclipse-temurin:25.0.5_8-jre-noble@sha256:23481dc33a759b79d62814ceb1ec27a0d1a84da9d7aab0609577427176fbb1b7
COPY --from=agent /out/nexus-agent /usr/local/bin/nexus-agent
COPY --from=artifacts /out/ /opt/nexus/
RUN install -d -o 1000 -g 1000 -m 0750 /data
ENV HOME=/data
USER 1000:1000
WORKDIR /data
EXPOSE 25565/tcp 9101/tcp
STOPSIGNAL SIGTERM
ENTRYPOINT ["/usr/local/bin/nexus-agent", "run", "--"]
CMD ["java", "-Duser.home=/data", "-jar", "/opt/nexus/paper.jar", "--nogui"]

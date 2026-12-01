# syntax=docker/dockerfile:1.7
ARG GO_IMAGE=golang:1.27-bookworm
ARG RUNTIME_IMAGE=gcr.io/distroless/static-debian13:nonroot

FROM --platform=$BUILDPLATFORM ${GO_IMAGE} AS source
WORKDIR /src/services
COPY services/go.mod services/go.sum ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download
COPY services/ ./

FROM source AS build
ARG TARGETOS
ARG TARGETARCH
ARG SERVICE
RUN --mount=type=cache,target=/go/pkg/mod \
    --mount=type=cache,target=/root/.cache/go-build \
    case "$SERVICE" in controlplane|operator|autoscaler|nexusctl) ;; *) exit 2 ;; esac && \
    CGO_ENABLED=0 GOOS="$TARGETOS" GOARCH="$TARGETARCH" go build -mod=readonly -trimpath -buildvcs=false \
      -ldflags="-s -w" -o /out/nexus "./cmd/$SERVICE"

FROM ${RUNTIME_IMAGE}
COPY --from=build /out/nexus /nexus
USER 65532:65532
ENTRYPOINT ["/nexus"]

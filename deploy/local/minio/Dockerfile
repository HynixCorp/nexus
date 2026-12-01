# syntax=docker/dockerfile:1.7
ARG ALPINE_IMAGE=docker.io/library/alpine:3.23.4@sha256:5b10f432ef3da1b8d4c7eb6c487f2f5a8f096bc91145e68878dd4a5019afde11
FROM --platform=$BUILDPLATFORM ${ALPINE_IMAGE} AS download
ARG TARGETARCH
RUN apk add --no-cache curl
WORKDIR /out
# Upstream community releases are available as binaries on GitHub.
RUN set -eu; \
    case "$TARGETARCH" in \
      amd64) \
        minio_sha=7c5bd8512c6e966455b1d198209358b2d191c77a83ab377c4073281065fb855f; \
        mc_sha=01f866e9c5f9b87c2b09116fa5d7c06695b106242d829a8bb32990c00312e891 ;; \
      arm64) \
        minio_sha=5c83cd2cf151717ba0243f73e1c7802ff36e272b67144bdd7f1f7d684fd6f03d; \
        mc_sha=14c8c9616cfce4636add161304353244e8de383b2e2752c0e9dad01d4c27c12c ;; \
      *) echo "Unsupported MinIO development image architecture: $TARGETARCH" >&2; exit 1 ;; \
    esac; \
    minio_release=RELEASE.2025-09-07T16-13-09Z; \
    mc_release=RELEASE.2025-08-13T08-35-41Z; \
    curl --fail --silent --show-error --location --retry 3 --output minio \
      "https://github.com/minio/minio/releases/download/$minio_release/minio.linux-$TARGETARCH.$minio_release"; \
    curl --fail --silent --show-error --location --retry 3 --output mc \
      "https://github.com/minio/mc/releases/download/$mc_release/mc.linux-$TARGETARCH.$mc_release"; \
    printf '%s  minio\n%s  mc\n' "$minio_sha" "$mc_sha" | sha256sum -c -; \
    chmod 0755 minio mc

FROM ${ALPINE_IMAGE}
RUN mkdir /data && chown 10001:10001 /data
COPY --from=download /out/minio /out/mc /usr/local/bin/
USER 10001:10001
ENV HOME=/tmp
EXPOSE 9000 9001
ENTRYPOINT ["/usr/local/bin/minio"]
CMD ["server", "/data"]

FROM golang:1.27.1-bookworm AS tools
RUN go install github.com/bufbuild/buf/cmd/buf@v1.75.0 && \
    go install google.golang.org/protobuf/cmd/protoc-gen-go@v1.36.12 && \
    go install connectrpc.com/connect/cmd/protoc-gen-connect-go@v1.21.1 && \
    go install sigs.k8s.io/controller-tools/cmd/controller-gen@v0.23.0

FROM node:24.21.0-bookworm AS node
RUN npm install --global pnpm@12.25.1

FROM eclipse-temurin:25-jdk-noble
RUN apt-get update && apt-get install -y --no-install-recommends \
    bash build-essential ca-certificates curl git jq openssl python3 unzip && \
    rm -rf /var/lib/apt/lists/*
COPY --from=tools /usr/local/go /usr/local/go
COPY --from=tools /go/bin/ /usr/local/bin/
COPY --from=node /usr/local/bin/ /usr/local/bin/
COPY --from=node /usr/local/lib/node_modules /usr/local/lib/node_modules
ENV PATH="/usr/local/go/bin:${PATH}"
RUN java -version && go version && node --version && pnpm --version && buf --version && \
    protoc-gen-go --version && protoc-gen-connect-go --version && controller-gen --version

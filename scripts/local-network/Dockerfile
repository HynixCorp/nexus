FROM alpine:3.23 AS downloads
RUN apk add --no-cache curl jq
COPY download.sh /download.sh
RUN sh /download.sh paper 26.3 273 /paper.jar && sh /download.sh velocity 4.3.1 45 /velocity.jar

FROM eclipse-temurin:25-jre-noble
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* && \
    install -d -o 1000 -g 1000 /data
COPY --from=downloads /paper.jar /velocity.jar /opt/nexus/
COPY --chmod=0644 plugins/ /opt/nexus/plugins/
COPY --chmod=0644 nexus-proxy.jar velocity.toml /opt/nexus/
COPY --chmod=0755 agent /usr/local/bin/nexus-agent
COPY --chmod=0755 entrypoint.sh /usr/local/bin/nexus-velocity
RUN chmod 0755 /opt/nexus/plugins
ENV HOME=/data
USER 1000:1000
WORKDIR /data

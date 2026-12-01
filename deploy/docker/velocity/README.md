# Velocity runtime image

Build from the repository root with Java 25 and Docker BuildKit.

```sh
./gradlew pluginJars
docker build -f deploy/docker/velocity/Dockerfile \
  --build-arg VELOCITY_BUILD=45 \
  -t nexus/velocity:4.3.1 .
```

The build fetches Velocity 4.3.1 build 45 through the PaperMC Fill API, verifies the published SHA-256, and installs the nexus-proxy jar. Velocity runs as UID/GID 1000 with a writable `/data` and `/tmp`, and listens on TCP 25565.

The entrypoint seeds `/data/velocity.toml` from the packaged template when it is absent. It writes `/data/forwarding.secret` using `NEXUS_VELOCITY_SECRET` and links the plugin into `/data/plugins`. Set the same secret on Paper and keep modern forwarding, proxy online mode, and `forwarding-secret-file = "forwarding.secret"` in any custom config. The Nexus proxy plugin populates the backend registry using `NEXUS_CONTROLPLANE_URL`, `NEXUS_TOKEN`, and `NEXUS_NATS_URL`.

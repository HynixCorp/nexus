# Paper runtime image

Build from the repository root with Java 25, Go module network access, and Docker BuildKit.

```sh
./gradlew pluginJars
docker build -f deploy/docker/paper-runtime/Dockerfile \
  --build-arg PAPER_BUILD=273 \
  --build-arg NEXUS_VERSION="$(git rev-parse --short HEAD)" \
  -t nexus/paper-runtime:26.3 .
```

The build fetches Paper 26.3 build 273 from the PaperMC Fill API and checks the published SHA-256. Use `PAPER_BUILD` to select a different 26.3 build. The production image runs as UID/GID 1000 with a writable `/data` and `/tmp`. It packages Paper at `/opt/nexus/paper.jar` and normalizes the seven Paper plugin artifacts to unversioned jar names under `/opt/nexus/plugins`. On a fresh volume, Paper downloads the matching vanilla server from Mojang before applying its patches.

The default launch is `nexus-agent run -- java -Duser.home=/data -jar /opt/nexus/paper.jar --nogui`. For a local standalone instance, keep `NEXUS_SERVER_ID` unset and publish port 25565. For an operator-managed pod the agent needs the template's `NEXUS_PLUGINS`, forwarding secret, and service account access to its MinecraftServer. See the [agent environment and operations](../../../docs/agent.md).

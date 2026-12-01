# Working in this repository (humans and coding agents)

Read `ARCHITECTURE.md` first: it is the contract between components.

## Layout & ownership
Each top-level module is owned by one workstream. **Only edit files inside the module(s) your task owns.**
If you need something from a shared module you do not own (`proto/`, `platform/*`, `services/api/`,
`build-logic/`, `gradle/libs.versions.toml`, `services/go.mod`):
- Prefer implementing it locally inside your module (e.g. a `support` package) and list it under
  "Promotion candidates" in your final report so it can be moved to the shared module later.
- Adding a dependency to `gradle/libs.versions.toml` / `services/go.mod` is allowed (keep the catalog alphabetical).
- Never change existing proto fields/CRD fields' meaning. Additive changes only, and call them out in your report.

## Toolchain
- Java 25 (Temurin), Gradle wrapper (`./gradlew`), Paper API 26.3, Velocity 4.3.1.
- Go 1.27 single module in `services/` (`go build ./...`, `go test ./...`).
- Codegen: `make proto` (buf → `services/gen`), `make crds` (controller-gen → `deploy/helm/nexus/crds`, deepcopy).
  Tools: `go install github.com/bufbuild/buf/cmd/buf@latest google.golang.org/protobuf/cmd/protoc-gen-go@latest connectrpc.com/connect/cmd/protoc-gen-connect-go@latest sigs.k8s.io/controller-tools/cmd/controller-gen@latest`.

## Commands
| Task | Command |
|---|---|
| Build one Java module | `./gradlew :games:uhc:build` |
| Build all plugin jars | `./gradlew pluginJars` → `build/plugins/` |
| Run a dev Paper server with a plugin | `./gradlew :games:uhc:runServer` (includes nexus-core) |
| Go build/test | `cd services && go build ./... && go test ./...` |
| Lint protos | `cd proto && buf lint` |

## Resource etiquette (shared dev machines)
Many agents may build concurrently on a machine with limited RAM/disk:
- Build only your module (`./gradlew :path:build`), not the whole repo, except for a final check.
- Do not build Docker images or start Kubernetes clusters locally unless your task says so.
- Booting a Paper dev server (`runServer`) is allowed for a short smoke test; stop it and delete `run/` afterwards.
- Never commit build outputs, `run/` directories, worlds, or secrets.

## Quality bar
- Production-quality code: clear names, small classes, Javadoc on public APIs, no TODO stubs left in delivered features.
- Tests for non-trivial logic (JUnit 6 + AssertJ; Go `testing`, table-driven; controller-runtime `envtest`/fake clients).
- Main thread safety on Paper: never block it; platform calls are async.
- Config is data: game rules/timings/loot live in YAML resources or server settings, not hard-coded constants.
- Player-facing text uses MiniMessage via the plugin's `lang/en_US.yml`.
- Commit in logical steps with Conventional Commit messages (`feat(uhc): ...`).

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

## Shared working tree protocol (parallel agents)
When several agents work in the same checkout at once:
- Touch only the paths you own. Ignore other agents' uncommitted changes in `git status`.
- Never run `git stash`, `git reset`, `git checkout -- <path>`, `git restore`, `git clean`, `git rebase`, `git commit -a`,
  `git add -A`/`git add .`, or repo-wide formatters.
- Commit only your paths: `git add -- <paths> && git commit -m "feat(x): ..." -- <paths>`; on `index.lock` errors wait and retry.
- A build failure inside a module you do not own is usually another agent mid-edit: wait 1–2 minutes and retry; never fix it yourself.
- Shared-library owners (platform/*, services/internal/platform, services/api) keep their code compiling at every step.
- Go: build/test only your packages (`go build ./cmd/x ./internal/x/...`); add deps with `go get mod@ver` (retry if go.mod changed);
  run `go mod tidy` only as a final step.

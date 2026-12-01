# NexusCore

NexusCore is the shared Paper plugin for the Nexus network. It registers `NexusApi` when it enables and supplies the transport, menu, dialog, sidebar, and translation services used by lobby and game plugins.

## Add NexusCore to a plugin

Use a compile-only Gradle dependency and declare a Paper server dependency. The root Paper convention shades the shared protobuf runtime, and Paper resolves the Nexus API through NexusCore's classloader.

```kotlin
dependencies {
    compileOnly(project(":platform:paper-core"))
}
```

```yaml
dependencies:
  server:
    NexusCore:
      load: BEFORE
      required: true
      join-classpath: true
```

Call `NexusApi.get()` during `onEnable()`. Register a message bundle before rendering player-facing text.

```java
NexusApi nexus = NexusApi.get();
nexus.messages().registerBundle(this);
ServerContext identity = nexus.context();
int teamSize = identity.intSetting("teams.size", 2);
```

## Identity and lifecycle

In a managed pod, identification starts asynchronously in `onLoad()` with a 750 ms deadline. NexusCore fills missing fields from pod environment, JVM properties, and local defaults. If Paper enables before the reply arrives, `context()` initially returns an immutable fallback snapshot. Subsequent calls see the agent-enriched identity when it arrives. The operator supplies `NEXUS_CONTROLPLANE_URL`, `NEXUS_TOKEN`, and `NEXUS_NATS_URL` in the pod environment so platform clients can be opened immediately.

Standalone mode is selected when `NEXUS_SERVER_ID` is absent. You can use `-Dnexus.serverId`, `-Dnexus.kind`, `-Dnexus.gameType`, `-Dnexus.template`, `-Dnexus.region`, `-Dnexus.maxPlayers`, `-Dnexus.ownerUuid`, `-Dnexus.displayName`, and `-Dnexus.settings` to set local identity. `nexus.settings` is a JSON object. Use `FakeControlPlaneClient` and `FakeNexusEvents` for standalone platform data.

```java
nexus.status().gameState(GameState.GAME_STATE_WAITING);
nexus.status().metadata("map", "Cove");
nexus.status().openSlots(12);

if (nexus.status().drainRequested()) {
    return;
}
```

The bridge samples Paper's online players and tick metrics on the server thread and sends a heartbeat asynchronously every five seconds. During a drain, Paper denies new logins, `drainRequested()` returns true, and the bridge advertises zero open slots. The heartbeat includes `nexus.drainClosed=true` once every connection that passed pre-login has joined or disconnected. A heartbeat response clearing the drain reopens logins, restores the available slots, and removes the acknowledgment from subsequent heartbeats. Match plugins can check the flag before starting new games. Managed `reportMatchResult` and `requestShutdown` return futures from the agent and log successful no-ops in standalone.

## Chest menus and sidebars

Create one stateful `Menu` instance per viewer. `render` rebuilds the view on the server thread. A click handler also runs there, on the tick after the inventory event, so it can safely open another menu. `MenuService.back` returns to the previous menu. Set `refreshTicks()` for periodic refresh or call `view.refresh()` after updating state on the main thread. Closing or replacing a view invalidates pending refreshes to that inventory.

```java
nexus.menus().open(player, new Menu(nexus.messages().translate(player, "lobby.play"), 3) {
    @Override
    protected void render(MenuView view) {
        view.set(13, ItemBuilder.of(Material.COMPASS)
            .name(nexus.messages().translate(view.viewer(), "lobby.browse"))
            .build(), click -> openBrowser(click.player()));
    }
});
```

`PaginatedMenu<T>` reserves one row for navigation. Its loader runs on a worker thread and returns a `CompletionStage<Page<T>>`. Adapt cursor-based RPCs inside your loader and return at most the provided page size. The icon and click callbacks run on the main thread. `ConfirmMenu` supplies a one-row confirmation with a back button.

```java
nexus.sidebars().show(player,
    viewer -> nexus.messages().translate(viewer, "game.title"),
    viewer -> List.of(nexus.messages().translate(viewer, "game.waiting")),
    20);
```

Sidebars update up to 15 Adventure lines in place and suppress the score numbers. `hide(player)` restores the previous scoreboard when the Nexus sidebar still owns the display.

## Native dialogs

`nexus.dialogs()` offers `text`, `number`, `singleChoice`, `multiChoice`, and `confirm`. Dialogs use Paper 26.3's dialog registry builders and `DialogAction.customClick`. A single-use callback checks the audience and validates the submitted fields on the main thread. Multi-select uses one native checkbox per choice.

```java
var response = nexus.dialogs().text(player,
    nexus.messages().translate(player, "lobby.rename"),
    nexus.messages().translate(player, "lobby.server-name"), currentName, 48);

Schedulers.onMain(this, response, (name, failure) -> {
    if (failure == null) name.ifPresent(value -> renameServer(player, value));
});
```

A Cancel button handles dismissal explicitly. Replacing a Nexus dialog, quitting, or exceeding the configured timeout completes input futures with an empty result and confirmation with false. The default timeout is 120 seconds in NexusCore's `config.yml`. For a cross-plugin prompt, call `cancel(player)` before replacing an open Nexus dialog with another UI.

## Messages, commands, and config

Bundle UTF-8 `lang/en_US.yml` plus any locales you support, such as `lang/es_EC.yml`. A file with the same name under the plugin's data folder can override individual keys. Player translation checks the full locale, the language, and then `en_US`. A key such as `NexusLobby:lobby.play` explicitly chooses a plugin bundle. Use MiniMessage `<brand>`, `<prefix>`, `<primary>`, `<accent>`, `<success>`, and `<error>` tags, and use `Placeholder.unparsed` for player-supplied text.

Register Brigadier commands through `LifecycleEvents.COMMANDS`. `CommandSupport` provides permissions, the single online player argument, and async replies. `Schedulers.async` runs a supplier on a worker thread, `Schedulers.sync` runs on the Paper thread, and `Schedulers.onMain` handles future completion on the Paper thread. Pending scheduler futures complete with `CancellationException` if Bukkit cancels their task or their owning plugin disables. An async action that has already started may finish running. Call platform futures without blocking the tick thread. Direct NATS player-location KV operations perform I/O and belong on a worker thread.

Use `NexusEvents.Subscription.ready()` to wait asynchronously for initial NATS subscription registration. The NATS client automatically resubscribes after a reconnect, and the readiness future stays completed. Use `NatsNexusEvents(Options.Builder, Runnable)` to supply connection options and run recovery after subscriptions and the active server-status watch resume. Core NATS messages sent while the subscription is disconnected can be lost. Connect RPC responses are limited to 8 MiB by default. The HTTP client constructors accept a custom byte limit.

```java
record LobbySettings(int refreshSeconds, int defaultPageSize) {}

LobbySettings settings = YamlConfigs.load(
    getDataFolder().toPath().resolve("lobby.yml"),
    LobbySettings.class,
    new LobbySettings(5, 18));
```

`YamlConfigs` writes typed defaults the first time and fills missing values when loading an edited file. It maps nested records without requiring Configurate annotations in the calling plugin.

## Platform helpers

- `PlanPause` (`us.jcedeno.nexus.core.plan`) reads the control plane's plan-pause marker. `marks(server)` checks for the `over-quota` tag and `visibleTags(server)` hides it from tag lines. `refused(failure, lastKnown)` recognizes a `StartServer` refused because of the owner's plan. `upgradeLink(url)` accepts only absolute HTTPS upgrade pages. The lobby uses it for badges and refused wakes, and NexusSurvival for the `/server` hosting plan tile.
- `LinkCodeClient` (`us.jcedeno.nexus.client`, in `platform/client`) requests dashboard link codes through `AuthService.CreateLinkCode` for a trusted issuer such as the lobby. `fromEnvironment` returns `null` without a token or the agent relay.

`/nexus info` shows identity and runtime mode. `/nexus status debug` shows the game state, capacity, slots, and drain flag. `/nexus reload lang` reloads registered bundles from disk. Status and reload require `nexus.status` and `nexus.reload`, respectively.

## Build and test

```sh
./gradlew :platform:client:build :platform:paper-core:build
./gradlew :platform:paper-core:runServer
```

The deployable JAR is `build/libs/nexus-core-*-all.jar` under this module. The optional JetStream integration test launches its own localhost broker when `NEXUS_TEST_NATS_SERVER` points to a `nats-server` executable.

```sh
NEXUS_TEST_NATS_SERVER="$(command -v nats-server)" ./gradlew :platform:client:test
```

package us.jcedeno.nexus.testing;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import us.jcedeno.nexus.client.ControlPlaneClient;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuService;
import us.jcedeno.nexus.core.sidebar.SidebarService;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.core.status.ServerStatus;
import us.jcedeno.nexus.core.text.Messages;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.MatchResult;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** In-memory NexusCore services for a server-thread test, with managed lifecycle by default. */
public final class FakeNexusApi implements NexusApi {
    /** Immutable server identity for a test instance. */
    public record Context(String gameType, ServerKind kind, int maxPlayers,
                          Optional<String> ownerUuid, Map<String, String> settings) implements ServerContext {
        public Context { settings = Map.copyOf(settings); }
        @Override public String serverId() { return "test-server"; }
        @Override public String templateId() { return gameType; }
        @Override public String region() { return "test"; }
        @Override public String displayName() { return gameType; }
    }

    /** Snapshot of the data the game exposes for heartbeat publication. */
    public record Heartbeat(GameState state, int slots, Map<String, String> metadata) {}
    /** Argument pair sent to the agent on recycle. */
    public record Shutdown(String reason, Duration delay) {}
    /** Sidebar callbacks registered for a viewer. */
    public record Sidebar(Function<Player, Component> title, Function<Player, List<Component>> lines, long periodTicks) {}

    private final Context context;
    private final boolean standalone;
    private final Messages messages;
    private final Status status;
    private final Map<UUID, Sidebar> shownSidebars = new HashMap<>();
    private final Map<UUID, List<Menu>> openMenus = new HashMap<>();

    private final SidebarService sidebars = new SidebarService() {
        @Override public void show(Player player, Function<Player, Component> title,
                                   Function<Player, List<Component>> lines, long periodTicks) {
            shownSidebars.put(player.getUniqueId(), new Sidebar(title, lines, periodTicks));
        }
        @Override public void hide(Player player) { shownSidebars.remove(player.getUniqueId()); }
    };

    private final MenuService menus = new MenuService() {
        @Override public void open(Player player, Menu menu) {
            openMenus.computeIfAbsent(player.getUniqueId(), ignored -> new ArrayList<>()).add(menu);
        }
        @Override public void back(Player player) {
            openMenus.computeIfPresent(player.getUniqueId(), (id, history) -> {
                history.removeLast();
                return history.isEmpty() ? null : history;
            });
        }
        @Override public void closeAll() { openMenus.clear(); }
    };

    private FakeNexusApi(Plugin owner, Context context, boolean standalone) {
        this.context = context;
        this.standalone = standalone;
        this.status = new Status();
        this.messages = new TestMessages();
        this.messages.registerBundle(owner);
    }

    /** Registers the fake with Bukkit so production code finds it with NexusApi.get(). */
    public static FakeNexusApi install(Plugin owner, Context context, boolean standalone) {
        var fake = new FakeNexusApi(owner, context, standalone);
        owner.getServer().getServicesManager().register(NexusApi.class, fake, owner, ServicePriority.Normal);
        return fake;
    }

    @Override public Context context() { return context; }
    @Override public Status status() { return status; }
    @Override public Messages messages() { return messages; }
    @Override public MenuService menus() { return menus; }
    @Override public SidebarService sidebars() { return sidebars; }
    @Override public boolean standalone() { return standalone; }
    @Override public ControlPlaneClient controlPlane() { throw new UnsupportedOperationException("No test control plane"); }
    @Override public NexusEvents events() { throw new UnsupportedOperationException("No test event transport"); }

    public Optional<Sidebar> sidebar(Player player) { return Optional.ofNullable(shownSidebars.get(player.getUniqueId())); }
    public Optional<Menu> menu(Player player) {
        return Optional.ofNullable(openMenus.get(player.getUniqueId())).map(List::getLast);
    }

    /** Captures status writes and asynchronous requests in invocation order for each endpoint. */
    public final class Status implements ServerStatus {
        private final List<Heartbeat> heartbeats = new ArrayList<>();
        private final List<MatchResult> results = new ArrayList<>();
        private final List<Shutdown> shutdowns = new ArrayList<>();
        private final Map<String, String> metadata = new HashMap<>();
        private GameState state = GameState.GAME_STATE_UNSPECIFIED;
        private int slots = context.maxPlayers();
        private boolean draining;
        private CompletableFuture<Void> reportReply = CompletableFuture.completedFuture(null);
        private CompletableFuture<Void> shutdownReply = CompletableFuture.completedFuture(null);

        private void capture() { heartbeats.add(new Heartbeat(state, slots, Map.copyOf(metadata))); }
        @Override public void gameState(GameState value) { state = value; capture(); }
        @Override public GameState gameState() { return state; }
        @Override public void openSlots(int value) { slots = value; capture(); }
        @Override public void metadata(String key, String value) { metadata.put(key, value); capture(); }
        @Override public CompletableFuture<Void> reportMatchResult(MatchResult result) { results.add(result); return reportReply; }
        @Override public CompletableFuture<Void> requestShutdown(String reason, Duration delay) {
            shutdowns.add(new Shutdown(reason, delay));
            return shutdownReply;
        }
        @Override public boolean drainRequested() { return draining; }

        public void draining(boolean value) { draining = value; }
        public void reportReply(CompletableFuture<Void> reply) { reportReply = reply; }
        public void shutdownReply(CompletableFuture<Void> reply) { shutdownReply = reply; }
        public List<Heartbeat> heartbeats() { return List.copyOf(heartbeats); }
        public List<MatchResult> results() { return List.copyOf(results); }
        public List<Shutdown> shutdowns() { return List.copyOf(shutdowns); }
    }

    private static final class TestMessages implements Messages {
        private final Map<String, String> translations = new HashMap<>();

        @Override public Component parse(String template, TagResolver... tags) {
            return MiniMessage.miniMessage().deserialize(template, tags);
        }

        @Override public Component translate(Audience audience, String key, TagResolver... tags) {
            return parse(translations.getOrDefault(key, key), tags);
        }

        @Override public void send(Audience audience, String key, TagResolver... tags) {
            audience.sendMessage(translate(audience, key, tags));
        }

        @Override public void registerBundle(Plugin plugin) {
            var resource = plugin.getResource("lang/en_US.yml");
            if (resource == null) return;
            try (var reader = new java.io.InputStreamReader(resource, java.nio.charset.StandardCharsets.UTF_8)) {
                var yaml = YamlConfiguration.loadConfiguration(reader);
                for (String key : yaml.getKeys(true)) {
                    if (yaml.isString(key)) translations.put(key, yaml.getString(key));
                }
            } catch (java.io.IOException error) {
                throw new java.io.UncheckedIOException(error);
            }
        }
    }
}

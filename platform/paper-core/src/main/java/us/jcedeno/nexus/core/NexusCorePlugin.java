package us.jcedeno.nexus.core;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.client.AgentClient;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.client.ControlPlaneClient;
import us.jcedeno.nexus.client.HttpAgentClient;
import us.jcedeno.nexus.client.HttpControlPlaneClient;
import us.jcedeno.nexus.client.NatsNexusEvents;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.core.command.CommandSupport;
import us.jcedeno.nexus.core.bedrock.PlayerUi;
import us.jcedeno.nexus.core.gui.Dialogs;
import us.jcedeno.nexus.core.gui.InventoryMenus;
import us.jcedeno.nexus.core.gui.MenuService;
import us.jcedeno.nexus.core.identity.PaperIdentity;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.core.moderation.PaperModeration;
import us.jcedeno.nexus.core.persistence.OnlineSnapshots;
import us.jcedeno.nexus.core.roles.PaperRoles;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.core.sidebar.ScoreboardSidebars;
import us.jcedeno.nexus.core.sidebar.SidebarService;
import us.jcedeno.nexus.core.status.HeartbeatStatus;
import us.jcedeno.nexus.core.status.ResolvedServerContext;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.core.status.ServerStatus;
import us.jcedeno.nexus.core.text.Messages;
import us.jcedeno.nexus.core.text.YamlMessages;
import us.jcedeno.nexus.proto.v1.ServerIdentity;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;

/** Wires the Nexus services into Paper and manages their lifetime. */
public final class NexusCorePlugin extends JavaPlugin {
    private final Map<String, String> environment = System.getenv();
    private final boolean standalone = environment.getOrDefault("NEXUS_SERVER_ID", "").isBlank();
    private AgentClient agent;
    private CompletableFuture<ServerIdentity> identify = CompletableFuture.completedFuture(ServerIdentity.getDefaultInstance());
    private RuntimeApi api;
    private ScheduledTask heartbeat;
    private PaperModeration moderation;
    private PaperRoles roles;
    private PaperIdentity identityDisplay;
    private PaperPreferences preferences;
    private PlayerUi playerUi;
    private OnlineSnapshots snapshots;

    @Override
    public void onLoad() {
        if (!standalone) {
            agent = new HttpAgentClient();
            identify = agent.identify().exceptionally(failure -> {
                getLogger().log(Level.FINE, "Nexus agent identity unavailable; using pod environment", failure);
                return ServerIdentity.getDefaultInstance();
            });
        }
    }

    @Override
    public void onEnable() {
        Schedulers.initialize(this);
        saveDefaultConfig();
        api = new RuntimeApi(identify.getNow(ServerIdentity.getDefaultInstance()));
        getServer().getServicesManager().register(NexusApi.class, api, this, ServicePriority.Normal);
        RuntimeApi runtime = api;
        identify.thenAccept(runtime::applyIdentity);
        registerCommands();
        moderation = PaperModeration.start(this, api, environment);
        identityDisplay = PaperIdentity.start(this, api, environment);
        roles = PaperRoles.start(this, api, environment);
        if (!standalone) {
            playerUi = new PlayerUi(this);
            preferences = PaperPreferences.start(this, environment);
            if (preferences != null) {
                getServer().getServicesManager().register(PaperPreferences.class, preferences, this, ServicePriority.Normal);
            }
        }
        new us.jcedeno.nexus.core.text.LanguageCommand(this, runtime.messages, preferences);
        String snapshotEndpoint = environment.get("NEXUS_SNAPSHOT_QUIESCE");
        if (snapshotEndpoint != null) snapshots = new OnlineSnapshots(this, URI.create(snapshotEndpoint));
        if (!standalone) {
            runtime.status.installAdmissionGate(this, runtime.messages.translate(getServer().getConsoleSender(), "nexus.draining"));
            heartbeat = getServer().getAsyncScheduler().runAtFixedRate(this, ignored ->
                Schedulers.sync(this, () -> runtime.status.heartbeat(getServer())), 50, 5000, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public void onDisable() {
        stop("online snapshot leases", () -> {
            if (snapshots != null) snapshots.close();
        });
        stop("heartbeat", () -> {
            if (heartbeat != null) heartbeat.cancel();
        });
        stop("moderation", () -> {
            if (moderation != null) moderation.close();
        });
        stop("network roles", () -> {
            if (roles != null) roles.close();
        });
        stop("network identity", () -> {
            if (identityDisplay != null) identityDisplay.close();
        });
        stop("network preferences", () -> {
            if (preferences != null) preferences.close();
        });
        stop("Bedrock forms", () -> {
            if (playerUi != null) playerUi.close();
        });
        stop("service registration", () -> getServer().getServicesManager().unregisterAll(this));
        stop("runtime services", () -> {
            if (api != null) api.close();
        });
        stop("agent connection", () -> {
            if (agent != null) agent.close();
        });
    }

    private void stop(String resource, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (Throwable failure) {
            getLogger().log(Level.WARNING, "Could not close Nexus " + resource, failure);
        }
    }

    private Sound menuSound() {
        String name = getConfig().getString("menus.click-sound", "minecraft:ui.button.click");
        if (name.isBlank()) return null;
        return Sound.sound(Key.key(name), Sound.Source.MASTER,
            (float) getConfig().getDouble("menus.click-volume", 0.4),
            (float) getConfig().getDouble("menus.click-pitch", 1.0));
    }

    private void registerCommands() {
        String sourceUrl = sourceUrl(environment.get("NEXUS_SOURCE_URL"));
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var source = Commands.literal("source").executes(context -> {
                var sender = context.getSource().getSender();
                sender.sendMessage(api.messages.translate(sender, "nexus.command.source", unparsed("url", sourceUrl))
                    .clickEvent(ClickEvent.openUrl(sourceUrl)));
                return 1;
            }).build();
            event.registrar().register(source, PlainTextComponentSerializer.plainText()
                .serialize(api.messages.translate(getServer().getConsoleSender(), "nexus.command.source-description")));

            var info = Commands.literal("info").executes(context -> info(context.getSource().getSender()));
            var status = Commands.literal("status").requires(CommandSupport.permission("nexus.status"))
                .executes(context -> status(context.getSource().getSender()))
                .then(Commands.literal("debug").executes(context -> status(context.getSource().getSender())));
            var reload = Commands.literal("reload").requires(CommandSupport.permission("nexus.reload"))
                .then(Commands.literal("lang").executes(context -> reloadLang(context.getSource().getSender())))
                .then(Commands.literal("roles").executes(context -> reloadRoles(context.getSource().getSender())));
            var root = Commands.literal("nexus").executes(context -> info(context.getSource().getSender()))
                .then(info).then(status).then(reload).build();
            String description = PlainTextComponentSerializer.plainText()
                .serialize(api.messages.translate(getServer().getConsoleSender(), "nexus.command.description"));
            event.registrar().register(root, description);
        });
    }

    static String sourceUrl(String configured) {
        if (configured != null) {
            try {
                var uri = URI.create(configured.strip());
                if (uri.getHost() != null && uri.getUserInfo() == null
                        && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                    return uri.toASCIIString();
                }
            } catch (IllegalArgumentException invalid) {
                // Keep the offer available if a deployment supplies a malformed URL.
            }
        }
        return "https://github.com/HynixCorp/nexus";
    }

    private int info(CommandSender sender) {
        ServerContext context = api.context();
        var messages = api.messages;
        String mode = PlainTextComponentSerializer.plainText().serialize(
            messages.translate(sender, standalone ? "nexus.command.standalone" : "nexus.command.connected"));
        messages.send(sender, "nexus.command.info",
            unparsed("name", context.displayName()), unparsed("id", context.serverId()), unparsed("game", context.gameType()),
            unparsed("region", context.region()), unparsed("mode", mode));
        return 1;
    }

    private int status(CommandSender sender) {
        int online = getServer().getOnlinePlayers().size();
        api.messages.send(sender, "nexus.command.status", unparsed("state", api.status.gameState().name()),
            unparsed("online", Integer.toString(online)), unparsed("max", Integer.toString(api.context().maxPlayers())),
            unparsed("slots", Integer.toString(api.status.advertisedSlots(online))),
            unparsed("draining", Boolean.toString(api.status.drainRequested())));
        return 1;
    }

    private int reloadLang(CommandSender sender) {
        var reload = Schedulers.async(this, () -> {
            api.messages.reload();
            return null;
        });
        Schedulers.onMain(this, reload, (ignored, failure) -> {
            if (failure != null) getLogger().log(Level.WARNING, "Could not reload language bundles", failure);
            api.messages.send(sender, failure == null ? "nexus.command.reload" : "nexus.command.reload-failed");
        });
        return 1;
    }

    private int reloadRoles(CommandSender sender) {
        if (roles == null) {
            api.messages.send(sender, "nexus.command.roles-off");
            return 0;
        }
        try {
            roles.reloadCatalog();
            api.messages.send(sender, "nexus.command.roles-reloaded");
            return 1;
        } catch (java.io.IOException | IllegalArgumentException invalid) {
            getLogger().warning("Could not reload roles.json: " + invalid.getMessage());
            api.messages.send(sender, "nexus.command.roles-reload-failed", unparsed("reason", String.valueOf(invalid.getMessage())));
            return 0;
        }
    }

    private final class RuntimeApi implements NexusApi, AutoCloseable {
        private final YamlMessages messages = new YamlMessages(NexusCorePlugin.this);
        private final InventoryMenus menus = new InventoryMenus(NexusCorePlugin.this,
            getConfig().getLong("menus.click-cooldown-millis", 160), menuSound());
        private final Dialogs dialogs = new Dialogs(NexusCorePlugin.this, messages, getConfig().getInt("dialogs.timeout-seconds", 120));
        private final ScoreboardSidebars sidebars = new ScoreboardSidebars(NexusCorePlugin.this);
        private final HeartbeatStatus status;
        private final int capacity = getServer().getMaxPlayers();
        private volatile ServerContext context;
        private ServerIdentity identity;
        private ControlPlaneClient controlPlane;
        private NexusEvents events;
        private boolean closed;

        private RuntimeApi(ServerIdentity identity) {
            applyIdentity(identity);
            status = new HeartbeatStatus(this::context, agent, getLogger());
        }

        private synchronized void applyIdentity(ServerIdentity identity) {
            if (closed || identity.equals(this.identity)) return;
            this.identity = identity;
            context = ResolvedServerContext.resolve(identity, environment, System.getProperties(), capacity, getLogger());
        }

        @Override
        public ServerContext context() {
            return context;
        }

        @Override
        public ServerStatus status() {
            return status;
        }

        @Override
        public MenuService menus() {
            return menus;
        }

        @Override
        public Dialogs dialogs() {
            return dialogs;
        }

        @Override
        public SidebarService sidebars() {
            return sidebars;
        }

        @Override
        public Messages messages() {
            return messages;
        }

        @Override
        public synchronized ControlPlaneClient controlPlane() {
            requirePlatform();
            if (controlPlane == null) {
                String url = platformValue(identity.getControlplaneUrl(), "NEXUS_CONTROLPLANE_URL", "http://127.0.0.1:8080");
                String token = platformValue(identity.getControlplaneToken(), "NEXUS_TOKEN", "");
                // The agent's loopback relay signs requests itself, so no token is sent to it.
                var access = ControlPlaneAccess.of(URI.create(url), token, environment);
                controlPlane = new HttpControlPlaneClient(access.url(), access.token());
            }
            return controlPlane;
        }

        @Override
        public synchronized NexusEvents events() {
            requirePlatform();
            if (events == null) {
                events = new NatsNexusEvents(platformValue(identity.getNatsUrl(), "NEXUS_NATS_URL", "nats://127.0.0.1:4222"));
            }
            return events;
        }

        @Override
        public boolean standalone() {
            return standalone;
        }

        private String platformValue(String supplied, String name, String fallback) {
            if (!supplied.isBlank()) return supplied;
            String value = environment.getOrDefault(name, "");
            return value.isBlank() ? fallback : value;
        }

        private void requirePlatform() {
            if (closed) throw new IllegalStateException("NexusCore is disabled");
            if (standalone) throw new IllegalStateException("Platform clients are unavailable in standalone mode");
        }

        @Override
        public void close() {
            ControlPlaneClient control;
            NexusEvents bus;
            synchronized (this) {
                closed = true;
                control = controlPlane;
                bus = events;
            }
            try (menus; sidebars; dialogs; control; bus) {
                // Close all services even if one fails.
            }
        }
    }
}

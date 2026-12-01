package us.jcedeno.nexus.core.moderation;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.protobuf.Timestamp;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.core.command.CommandSupport;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.core.item.ItemBuilder;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.proto.v1.CreateReportRequest;
import us.jcedeno.nexus.proto.v1.CreateReportResponse;
import us.jcedeno.nexus.proto.v1.GetActivePunishmentsRequest;
import us.jcedeno.nexus.proto.v1.GetActivePunishmentsResponse;
import us.jcedeno.nexus.proto.v1.ModerationChatLine;
import us.jcedeno.nexus.proto.v1.PunishmentEvent;
import us.jcedeno.nexus.proto.v1.ReportCategory;
import us.jcedeno.nexus.proto.v1.ReportEvent;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;

/** Bridges Bukkit moderation events and commands to the authenticated Nexus APIs. */
public final class PaperModeration implements Listener, AutoCloseable {
    private static final String SERVICE = "ModerationService";
    private static final String PUNISHMENTS = "nexus.moderation.punishment";
    private static final String REPORTS = "nexus.moderation.report";
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private final JavaPlugin plugin;
    private final NexusApi api;
    private final ConnectTransport transport;
    private final String server;
    private final boolean failClosed;
    private final Duration ttl;
    private final Clock clock = Clock.systemUTC();
    private final ChatHistory chat;
    private final ConcurrentHashMap<UUID, MuteSession> sessions = new ConcurrentHashMap<>();
    private final Cache<String, Boolean> notified = Caffeine.newBuilder().maximumSize(10_000)
        .expireAfterWrite(Duration.ofMinutes(2)).build();
    private NexusEvents.Subscription punishmentSubscription;
    private NexusEvents.Subscription reportSubscription;
    private ScheduledTask maintenance;
    private volatile boolean closed;

    /** Starts moderation on an opted-in managed Paper server. */
    public static PaperModeration start(JavaPlugin plugin, NexusApi api, Map<String, String> env) {
        boolean enabled = Boolean.parseBoolean(env.getOrDefault("NEXUS_MODERATION_ENABLED",
            Boolean.toString(plugin.getConfig().getBoolean("moderation.enabled", false))));
        if (api.standalone() || !enabled) return null;
        var moderation = new PaperModeration(plugin, api, env);
        try {
            moderation.register();
            return moderation;
        } catch (RuntimeException failure) {
            moderation.close();
            throw failure;
        }
    }

    private PaperModeration(JavaPlugin plugin, NexusApi api, Map<String, String> env) {
        this.plugin = plugin;
        this.api = api;
        server = env.get("NEXUS_SERVER_ID");
        failClosed = plugin.getConfig().getBoolean("moderation.mute-fail-closed", false);
        ttl = Duration.ofSeconds(Math.clamp(plugin.getConfig().getInt("moderation.mute-refresh-seconds", 5), 1, 30));
        chat = new ChatHistory(Math.clamp(plugin.getConfig().getInt("moderation.report-chat-lines", 10), 0, 20));
        // Through the agent's relay the pod's current token is added to each request.
        var access = ControlPlaneAccess.fromEnvironment(env);
        transport = new ConnectTransport(access.url(), access.token(), Duration.ofSeconds(3));
    }

    private void register() {
        var events = api.events();
        punishmentSubscription = events.subscribe(PUNISHMENTS, PunishmentEvent.parser(), this::punishment);
        reportSubscription = events.subscribe(REPORTS, ReportEvent.parser(), this::reportNotice);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getServer().getOnlinePlayers().forEach(this::join);
        maintenance = plugin.getServer().getAsyncScheduler().runAtFixedRate(plugin,
            ignored -> sessions.forEach(this::refresh), 1, 1, TimeUnit.SECONDS);
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var command = Commands.literal("report")
                .requires(source -> CommandSupport.playerOnly().test(source) && source.getSender().hasPermission("nexus.moderation.report"))
                .then(CommandSupport.onlinePlayer("player").then(Commands.argument("reason", StringArgumentType.greedyString())
                    .executes(this::openReport))).build();
            event.registrar().register(command, PLAIN.serialize(api.messages().translate(
                plugin.getServer().getConsoleSender(), "moderation.report.description")));
        });
    }

    @EventHandler
    private void onJoin(PlayerJoinEvent event) {
        join(event.getPlayer());
    }

    private void join(Player player) {
        UUID id = player.getUniqueId();
        chat.join(id);
        var session = new MuteSession(clock, server, ttl);
        sessions.put(id, session);
        refresh(id, session);
    }

    @EventHandler
    private void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        sessions.remove(id);
        chat.quit(id);
    }

    private void refresh(UUID player, MuteSession session) {
        if (closed) return;
        session.refresh(() -> {
            var request = GetActivePunishmentsRequest.newBuilder().setPlayerUuid(player.toString()).setServerId(server).build();
            return transport.call(SERVICE, "GetActivePunishments", request, GetActivePunishmentsResponse.parser(), true)
                .thenApply(GetActivePunishmentsResponse::getPunishmentsList);
        });
    }

    private void punishment(PunishmentEvent event) {
        if (closed || !event.hasPunishment()) return;
        var punishment = event.getPunishment();
        UUID player;
        try {
            player = UUID.fromString(punishment.getPlayerUuid());
        } catch (IllegalArgumentException malformed) {
            return;
        }
        var session = sessions.get(player);
        if (session != null && session.update(punishment)) refresh(player, session);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    private void enforceMute(AsyncChatEvent event) {
        var player = event.getPlayer();
        var session = sessions.get(player.getUniqueId());
        var decision = session == null ? new MuteSession.Decision(MuteSession.State.LOADING, null) : session.decision(failClosed);
        if (decision.state() == MuteSession.State.ALLOWED) return;
        event.setCancelled(true);
        Schedulers.sync(plugin, () -> {
            if (!player.isOnline()) return;
            switch (decision.state()) {
                case MUTED -> api.messages().send(player, "moderation.muted", unparsed("reason", decision.punishment().getReason()));
                case LOADING -> api.messages().send(player, "moderation.loading");
                case UNAVAILABLE -> api.messages().send(player, "moderation.unavailable");
                default -> { }
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    private void recordChat(AsyncChatEvent event) {
        var player = event.getPlayer();
        String message = PLAIN.serialize(event.message()).replace("\u0000", "");
        if (message.getBytes(StandardCharsets.UTF_8).length > 1024) return;
        Instant now = clock.instant();
        var line = ModerationChatLine.newBuilder().setPlayerUuid(player.getUniqueId().toString()).setPlayerName(player.getName())
            .setMessage(message).setAt(Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano())).build();
        var viewers = event.viewers().stream().filter(Player.class::isInstance).map(Player.class::cast).map(Player::getUniqueId).toList();
        chat.record(line, viewers);
    }

    private int openReport(CommandContext<CommandSourceStack> context) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        var reporter = (Player) context.getSource().getSender();
        var target = CommandSupport.resolveOnlinePlayer(context, "player");
        String reason = StringArgumentType.getString(context, "reason").strip();
        if (target.getUniqueId().equals(reporter.getUniqueId())) {
            api.messages().send(reporter, "moderation.report.self");
            return 0;
        }
        if (reason.isEmpty() || reason.getBytes(StandardCharsets.UTF_8).length > 1024) {
            api.messages().send(reporter, "moderation.report.reason");
            return 0;
        }
        var draft = CreateReportRequest.newBuilder().setReporterUuid(reporter.getUniqueId().toString()).setServerId(server)
            .setTargetUuid(target.getUniqueId().toString()).setMessage(reason).addAllChatContext(chat.snapshot(reporter.getUniqueId())).build();
        api.menus().open(reporter, new ReportMenu(reporter, target.getName(), draft));
        return 1;
    }

    private void submit(Player player, CreateReportRequest report) {
        var call = transport.call(SERVICE, "CreateReport", report, CreateReportResponse.parser(), false);
        Schedulers.onMain(plugin, call, (reply, failure) -> {
            if (!player.isOnline()) return;
            if (failure != null) api.messages().send(player, ReportFailure.of(failure).messageKey());
            else api.messages().send(player, "moderation.report.sent", unparsed("id", reply.getReport().getId()));
        });
    }

    private void reportNotice(ReportEvent event) {
        if (closed || event.getReportId().isEmpty() || notified.asMap().putIfAbsent(event.getReportId(), true) != null) return;
        Schedulers.sync(plugin, () -> {
            for (Player staff : plugin.getServer().getOnlinePlayers()) {
                if (staff.hasPermission("nexus.moderation.reports.notify")) {
                    api.messages().send(staff, "moderation.report.notice", unparsed("server", event.getServerId()),
                        unparsed("category", categoryName(event.getCategory())), unparsed("id", event.getReportId()));
                }
            }
        });
    }

    private static String categoryName(ReportCategory category) {
        return category.name().replace("REPORT_CATEGORY_", "").toLowerCase(Locale.ROOT);
    }

    @Override
    public void close() {
        closed = true;
        HandlerList.unregisterAll(this);
        if (maintenance != null) maintenance.cancel();
        if (punishmentSubscription != null) punishmentSubscription.close();
        if (reportSubscription != null) reportSubscription.close();
        transport.close();
        sessions.clear();
        chat.clear();
    }

    private final class ReportMenu extends Menu {
        private final CreateReportRequest draft;
        private boolean submitted;

        private ReportMenu(Player viewer, String target, CreateReportRequest draft) {
            super(api.messages().translate(viewer, "moderation.report.menu", unparsed("player", target)), 1);
            this.draft = draft;
        }

        @Override
        protected void render(MenuView view) {
            item(view, 1, ReportCategory.REPORT_CATEGORY_CHEATING, Material.DIAMOND_SWORD);
            item(view, 3, ReportCategory.REPORT_CATEGORY_CHAT, Material.WRITABLE_BOOK);
            item(view, 5, ReportCategory.REPORT_CATEGORY_GRIEFING, Material.FLINT_AND_STEEL);
            item(view, 7, ReportCategory.REPORT_CATEGORY_OTHER, Material.PAPER);
        }

        private void item(MenuView view, int slot, ReportCategory category, Material icon) {
            var text = api.messages().translate(view.viewer(), "moderation.report.categories." + categoryName(category));
            view.set(slot, ItemBuilder.of(icon).name(text).build(), click -> {
                Player player = click.player();
                if (submitted || !player.hasPermission("nexus.moderation.report")) return;
                submitted = true;
                player.closeInventory();
                submit(player, draft.toBuilder().setCategory(category).build());
            });
        }
    }
}

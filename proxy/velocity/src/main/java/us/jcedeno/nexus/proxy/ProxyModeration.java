package us.jcedeno.nexus.proxy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.proxy.Player;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import net.kyori.adventure.text.Component;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.proto.v1.GetActivePunishmentsRequest;
import us.jcedeno.nexus.proto.v1.GetActivePunishmentsResponse;
import us.jcedeno.nexus.proto.v1.Punishment;
import us.jcedeno.nexus.proto.v1.PunishmentEvent;
import us.jcedeno.nexus.proto.v1.StaffChatEvent;
import us.jcedeno.nexus.proxy.bedrock.BedrockPlayers;

/** Enforces network and server bans and handles moderation notifications at the proxy. */
public final class ProxyModeration implements AutoCloseable {
    static final String PUNISHMENTS = "nexus.moderation.punishment";
    static final String STAFF_CHAT = "nexus.moderation.staff-chat";
    private final NexusProxyPlugin plugin;
    private final ConnectTransport enforcement;
    private final ConnectTransport staff;
    private final List<NexusEvents.Subscription> subscriptions = new ArrayList<>();
    private final Cache<String, Boolean> delivered = Caffeine.newBuilder().maximumSize(20_000)
            .expireAfterWrite(Duration.ofMinutes(2)).build();
    private final AtomicLong nextFailureLog = new AtomicLong();
    private volatile BanChecks checks;

    ProxyModeration(NexusProxyPlugin plugin) {
        this.plugin = plugin;
        var config = plugin.settings;
        enforcement = new ConnectTransport(config.api(), config.token(), Duration.ofSeconds(2));
        staff = config.moderation().staffToken().isBlank() ? null
                : new ConnectTransport(config.api(), config.moderation().staffToken(), Duration.ofSeconds(4));
        reload(config.moderation());
    }

    void start() {
        subscriptions.add(plugin.events.subscribe(PUNISHMENTS, PunishmentEvent.parser(), this::punishment));
        subscriptions.add(plugin.events.subscribe(STAFF_CHAT, StaffChatEvent.parser(), this::staffChat));
        plugin.proxy.getEventManager().register(plugin, this);
        new ModerationCommands(plugin, this).register();
    }

    void reload(ModerationSettings settings) {
        checks = new BanChecks(settings.ttl(), Ticker.systemTicker(), Clock.systemUTC(), key -> {
            var body = GetActivePunishmentsRequest.newBuilder().setPlayerUuid(key.player().toString()).setIpHash(key.hash())
                    .setObserveIp(!key.hash().isEmpty()).build();
            return enforcement.call("ModerationService", "GetActivePunishments", body, GetActivePunishmentsResponse.parser(), true)
                    .thenApply(GetActivePunishmentsResponse::getPunishmentsList);
        });
    }

    boolean staffConfigured() {
        return staff != null;
    }

    <T extends MessageLite> CompletableFuture<T> staffCall(String method, MessageLite body, Parser<T> parser, boolean read) {
        return staff.call("ModerationService", method, body, parser, read);
    }

    /** Runs before the player receives an initial backend. */
    @Subscribe
    public EventTask onModerationLogin(LoginEvent event) {
        return EventTask.resumeWhenComplete(check(event.getPlayer(), "").thenAccept(message -> {
            if (message != null) event.setResult(LoginEvent.ComponentResult.denied(message));
        }));
    }

    /** Closes the interval between an accepted login and visibility to the NATS event handler. */
    @Subscribe
    public void onModerationPostLogin(PostLoginEvent event) {
        Player player = event.getPlayer();
        check(player, "").thenAccept(message -> {
            if (message != null && player.isActive()) player.disconnect(message);
        });
    }

    /** Applies scoped bans to each destination, including static lobbies and direct transfers. */
    @Subscribe(priority = Short.MIN_VALUE)
    public EventTask onModerationTransfer(ServerPreConnectEvent event) {
        if (!event.getResult().isAllowed()) return null;
        Player player = event.getPlayer();
        String server = event.getResult().getServer().orElseThrow().getServerInfo().getName();
        return EventTask.resumeWhenComplete(check(player, server).thenAccept(message -> {
            if (message == null) return;
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            if (player.getCurrentServer().isEmpty()) player.disconnect(message);
            else player.sendMessage(message);
        }));
    }

    /** Rechecks after the switch in case an event arrived while the connection was in progress. */
    @Subscribe
    public void onModerationSwitch(ServerPostConnectEvent event) {
        enforceBan(event.getPlayer());
    }

    private CompletableFuture<Component> check(Player player, String server) {
        var settings = plugin.settings.moderation();
        String hash = BanChecks.addressHash(player.getRemoteAddress().getAddress(), settings.ipKey());
        return lookupBan(player, hash, server).handle((ban, error) -> {
            if (error == null) return ban.map(value -> banScreen(player, value)).orElse(null);
            long now = System.currentTimeMillis();
            long next = nextFailureLog.get();
            if (now >= next && nextFailureLog.compareAndSet(next, now + 30_000)) {
                plugin.log.warn("Could not reach the moderation service for a ban check");
            }
            return settings.failClosed() ? plugin.messages.forSource(player).get("moderation-unavailable") : null;
        });
    }

    private CompletableFuture<java.util.Optional<Punishment>> lookupBan(Player player, String hash, String server) {
        var identities = BedrockPlayers.moderationIds(player);
        var snapshot = checks;
        return snapshot.check(new BanChecks.Key(identities.getFirst(), hash), server).thenCompose(ban -> {
            if (ban.isPresent() || identities.size() == 1) return CompletableFuture.completedFuture(ban);
            return snapshot.check(new BanChecks.Key(identities.getLast(), hash), server);
        });
    }

    private Component banScreen(Player player, Punishment p) {
        String remaining = p.hasExpiresAt() ? BanChecks.remaining(p, Instant.now()) : "";
        String appeal = plugin.settings.moderation().appealUrl();
        var screen = plugin.messages.forSource(player).get("moderation-ban", "reason", p.getReason())
                .append(plugin.messages.forSource(player).get(p.hasExpiresAt() ? "moderation-remaining" : "moderation-permanent",
                        "remaining", remaining));
        if (!appeal.isEmpty()) screen = screen.append(plugin.messages.forSource(player).get("moderation-appeal", "url", appeal));
        return screen;
    }

    private void punishment(PunishmentEvent event) {
        if (!event.hasPunishment() || event.getEventId().isEmpty()
                || delivered.asMap().putIfAbsent(event.getEventId(), true) != null) return;
        Punishment p = event.getPunishment();
        if (BanChecks.ban(p.getKind())) {
            checks.invalidate(p.getPlayerUuid(), p.getMatchesIp());
            if (p.hasRevokedAt() || !BanChecks.expires(p).isAfter(Instant.now())) return;
            plugin.proxy.getAllPlayers().stream().filter(player -> inScope(player, p))
                .filter(player -> p.getMatchesIp() || BedrockPlayers.moderationIds(player).stream()
                    .anyMatch(id -> id.toString().equals(p.getPlayerUuid())))
                .forEach(this::enforceBan);
            return;
        }
        if (!p.hasIssuedAt() || Instant.ofEpochSecond(p.getIssuedAt().getSeconds()).isBefore(Instant.now().minusSeconds(30))) return;
        plugin.local(p.getPlayerUuid()).filter(player -> inScope(player, p)).ifPresent(player -> {
            switch (p.getKind()) {
                case PUNISHMENT_KIND_KICK -> player.disconnect(plugin.messages.forSource(player).get("moderation-kicked", "reason", p.getReason()));
                case PUNISHMENT_KIND_WARN -> player.sendMessage(plugin.messages.forSource(player).get("moderation-warned", "reason", p.getReason()));
                default -> { }
            }
        });
    }

    private void enforceBan(Player player) {
        String server = NexusProxyPlugin.currentId(player);
        String hash = BanChecks.addressHash(player.getRemoteAddress().getAddress(), plugin.settings.moderation().ipKey());
        lookupBan(player, hash, server).thenAccept(ban -> {
            if (player.isActive() && ban.isPresent() && inScope(player, ban.get())) player.disconnect(banScreen(player, ban.get()));
        }).exceptionally(error -> null);
    }

    private static boolean inScope(Player player, Punishment p) {
        return p.getServerId().isEmpty() || p.getServerId().equals(NexusProxyPlugin.currentId(player));
    }

    private void staffChat(StaffChatEvent event) {
        if (event.getEventId().isEmpty() || !event.hasSentAt()
                || Instant.ofEpochSecond(event.getSentAt().getSeconds()).isBefore(Instant.now().minusSeconds(30))
                || delivered.asMap().putIfAbsent(event.getEventId(), true) != null) return;
        java.util.function.Consumer<com.velocitypowered.api.command.CommandSource> send = source ->
            source.sendMessage(plugin.messages.forSource(source).get("moderation-staff-chat", "name", event.getSenderName(),
                "message", event.getMessage()));
        plugin.proxy.getAllPlayers().stream().filter(p -> p.hasPermission("nexus.moderation.staffchat")).forEach(send);
        send.accept(plugin.proxy.getConsoleCommandSource());
    }

    @Override
    public void close() {
        plugin.proxy.getEventManager().unregisterListener(plugin, this);
        subscriptions.forEach(NexusEvents.Subscription::close);
        enforcement.close();
        if (staff != null) staff.close();
    }
}

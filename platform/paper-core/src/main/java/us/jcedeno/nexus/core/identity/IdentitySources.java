package us.jcedeno.nexus.core.identity;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.client.economy.EconomyClient;
import us.jcedeno.nexus.client.social.SocialClient;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.proto.v1.EconomyPlayerChangedEvent;
import us.jcedeno.nexus.proto.v1.GetGuildTagsRequest;
import us.jcedeno.nexus.proto.v1.SocialEvent;
import us.jcedeno.nexus.proto.v1.SocialEventKind;

final class IdentitySources implements AutoCloseable {
    private static final String GUILD_TAGS_SUBJECT = "nexus.social.guild-tags";
    private final JavaPlugin plugin;
    private final NexusApi api;
    private final EconomyClient economy;
    private final SocialClient social;
    private final Display display;
    private final Map<UUID, Entry> entries = new HashMap<>();
    private final List<NexusEvents.Subscription> subscriptions = new ArrayList<>();
    private final BukkitTask refresh;

    interface Display {
        void update(Player player, Component rank, String guild);
    }

    static IdentitySources start(JavaPlugin plugin, NexusApi api, Map<String, String> env, Display display) {
        var access = ControlPlaneAccess.fromEnvironment(env);
        return access.authorized() ? new IdentitySources(plugin, api, access, display) : null;
    }

    private IdentitySources(JavaPlugin plugin, NexusApi api, ControlPlaneAccess access, Display display) {
        this.plugin = plugin;
        this.api = api;
        this.display = display;
        economy = new EconomyClient(access.url(), access.token());
        social = SocialClient.connect(access.url(), access.token());
        long period = Math.clamp(plugin.getConfig().getLong("identity.refresh-seconds", 60), 10, 3600) * 20;
        refresh = plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            for (Entry entry : entries.values()) {
                refreshRank(entry);
                refreshGuild(entry);
            }
        }, period, period);
        try {
            var events = api.events();
            subscribe(events.subscribe(EconomyClient.ENTITLEMENT_SUBJECT, EconomyPlayerChangedEvent.parser(),
                event -> change(event.getPlayerUuid(), this::refreshRank)));
            subscribe(events.subscribe(GUILD_TAGS_SUBJECT, SocialEvent.parser(), event -> {
                if (event.getKind() == SocialEventKind.SOCIAL_EVENT_KIND_GUILD_CHANGED) {
                    for (String player : event.getRecipientUuidsList()) change(player, this::refreshGuild);
                }
            }));
        } catch (RuntimeException unavailable) {
            plugin.getLogger().fine("Identity events are unavailable; using periodic refresh");
        }
    }

    private void subscribe(NexusEvents.Subscription subscription) {
        subscriptions.add(subscription);
        subscription.ready().exceptionally(failure -> {
            plugin.getLogger().fine("Identity event subscription failed; using periodic refresh");
            return null;
        });
    }

    private void change(String player, Consumer<Entry> consumer) {
        final UUID id;
        try {
            id = UUID.fromString(player);
        } catch (IllegalArgumentException malformed) {
            return;
        }
        Schedulers.sync(plugin, () -> {
            Entry entry = entries.get(id);
            if (entry != null) consumer.accept(entry);
        });
    }

    void join(Player player) {
        var entry = new Entry(player);
        entries.put(player.getUniqueId(), entry);
        refreshRank(entry);
        refreshGuild(entry);
        // Velocity can publish the destination after Paper observes the join.
        for (long delay : List.of(20L, 100L)) {
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (!current(entry)) return;
                if (!entry.rankReady) refreshRank(entry);
                if (!entry.guildReady) refreshGuild(entry);
            }, delay);
        }
    }

    void quit(UUID player) {
        entries.remove(player);
    }

    private boolean current(Entry entry) {
        return entries.get(entry.player.getUniqueId()) == entry;
    }

    private void refreshRank(Entry entry) {
        if (entry.rankBusy) {
            entry.rankDirty = true;
            return;
        }
        entry.rankBusy = true;
        UUID id = entry.player.getUniqueId();
        Schedulers.onMain(plugin, fetch(() -> economy.getEntitlements(id)), (value, failure) -> {
            if (!current(entry)) return;
            entry.rankBusy = false;
            if (failure == null) {
                entry.rankReady = true;
                entry.rank = api.messages().parse(value.getSupporter().getPrefix());
                entry.rankExpires = value.hasSupporterExpiresAt()
                    ? Instant.ofEpochSecond(value.getSupporterExpiresAt().getSeconds(), value.getSupporterExpiresAt().getNanos())
                    : null;
            }
            if (entry.rankExpires != null && !Instant.now().isBefore(entry.rankExpires)) {
                entry.rank = Component.empty();
            }
            display.update(entry.player, entry.rank, entry.guild);
            if (entry.rankDirty) {
                entry.rankDirty = false;
                refreshRank(entry);
            }
        });
    }

    private void refreshGuild(Entry entry) {
        if (entry.guildBusy) {
            entry.guildDirty = true;
            return;
        }
        entry.guildBusy = true;
        var request = GetGuildTagsRequest.newBuilder().addPlayerUuids(entry.player.getUniqueId().toString()).build();
        Schedulers.onMain(plugin, fetch(() -> social.getGuildTags(request)), (value, failure) -> {
            if (!current(entry)) return;
            entry.guildBusy = false;
            if (failure == null) {
                entry.guildReady = true;
                entry.guild = value.getTagsCount() == 0 ? "" : value.getTags(0).getTag();
            }
            display.update(entry.player, entry.rank, entry.guild);
            if (entry.guildDirty) {
                entry.guildDirty = false;
                refreshGuild(entry);
            }
        });
    }

    private static <T> CompletableFuture<T> fetch(Supplier<CompletableFuture<T>> operation) {
        return CompletableFuture.supplyAsync(operation).thenCompose(future -> future);
    }

    @Override
    public void close() {
        refresh.cancel();
        entries.clear();
        subscriptions.forEach(NexusEvents.Subscription::close);
        try (economy; social) {
            // Release both HTTP clients.
        }
    }

    private static final class Entry {
        private final Player player;
        private Component rank = Component.empty();
        private String guild = "";
        private Instant rankExpires;
        private boolean rankReady, guildReady, rankBusy, guildBusy, rankDirty, guildDirty;

        private Entry(Player player) {
            this.player = player;
        }
    }
}

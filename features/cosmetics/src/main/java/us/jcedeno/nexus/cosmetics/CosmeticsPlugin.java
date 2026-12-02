package us.jcedeno.nexus.cosmetics;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.client.economy.EconomyClient;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.cosmetics.CosmeticHooks;
import us.jcedeno.nexus.core.identity.IdentityCosmetics;
import us.jcedeno.nexus.core.identity.PaperIdentity;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.cosmetics.Catalog.Slot;
import us.jcedeno.nexus.proto.v1.EconomyPlayerChangedEvent;
import us.jcedeno.nexus.proto.v1.EconomyPrice;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Deployable Paper plugin for the Nexus wardrobe and game cosmetics. */
public final class CosmeticsPlugin extends JavaPlugin implements Listener {
    private final Set<UUID> hidesOthers = ConcurrentHashMap.newKeySet();
    private final List<NexusEvents.Subscription> subscriptions = new ArrayList<>();
    private NexusApi api;
    private ExecutorService worker;
    private OwnershipProvider provider;
    private NamespacedKey hideKey;
    private Catalog catalog;
    private Settings settings;
    private Loadouts loadouts;
    private Effects effects;
    private Visuals visuals;
    private IdentityDisplay identity;
    private boolean composedIdentity;
    private Wardrobe wardrobe;
    private BukkitTask task;
    private long nextLog;
    private long nextCatalogLog;
    private Map<String, EconomyPrice> offers = Map.of();
    private boolean fetchingOffers;

    @Override
    public void onEnable() {
        api = NexusApi.get();
        saveDefaultConfig();
        catalog = readCatalog();
        String store = api.context().setting("cosmetics.store-base-url")
            .orElseGet(() -> System.getenv().getOrDefault("NEXUS_STORE_BASE_URL", getConfig().getString("store-base-url", "")));
        settings = Settings.read(getConfig(), store);
        api.messages().registerBundle(this);
        hideKey = new NamespacedKey(this, "hide-others");
        provider = api.standalone() ? new OwnershipProvider.Development(catalog) : new EconomyOwnership(catalog, System.getenv());
        worker = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("nexus-cosmetics-", 0).factory());
        loadouts = new Loadouts(provider, worker, action -> Schedulers.sync(this, action), this::loadFailed);
        visuals = new Visuals(this, settings, hidesOthers::contains, this::sampleTps);
        effects = new Effects(settings, catalog, loadouts, visuals::emit, this::lobby, visuals::active, System::nanoTime);
        identity = new IdentityDisplay(catalog, loadouts, hidesOthers::contains);
        wardrobe = new Wardrobe(api, settings, catalog, loadouts, visuals, effects, this::lobby, this::togglePrivacy,
            hidesOthers::contains, this::price);

        var services = getServer().getServicesManager();
        services.register(CosmeticHooks.class, effects, this, ServicePriority.Normal);
        services.register(CosmeticIdentity.class, identity, this, ServicePriority.Normal);
        var events = getServer().getPluginManager();
        composedIdentity = services.load(PaperIdentity.class) != null;
        if (composedIdentity) services.register(IdentityCosmetics.class, identity, this, ServicePriority.Normal);
        else events.registerEvents(identity, this);
        events.registerEvents(this, this);
        commands();
        if (!api.standalone()) {
            subscribe();
            refreshOffers();
        }
        getServer().getOnlinePlayers().forEach(this::join);
        task = getServer().getScheduler().runTaskTimer(this, this::tick, 1, 1);
        getLogger().info("Loaded " + catalog.ids().size() + " wardrobe cosmetics");
    }

    @Override
    public void onDisable() {
        if (task != null) task.cancel();
        getServer().getServicesManager().unregisterAll(this);
        for (var subscription : subscriptions) subscription.close();
        subscriptions.clear();
        if (wardrobe != null) wardrobe.close();
        if (visuals != null) visuals.clear();
        if (identity != null) getServer().getOnlinePlayers().forEach(identity::clearStandaloneTab);
        if (loadouts != null) loadouts.clear();
        if (worker != null) worker.shutdownNow();
        if (provider != null) provider.close();
        hidesOthers.clear();
    }

    /** Loads a joining player's ownership asynchronously, with visuals absent until it is available. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        join(event.getPlayer());
    }

    /** Clears the cache and any displays belonging to the departing player. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        hidesOthers.remove(id);
        loadouts.quit(id);
        visuals.quit(id);
        identity.clearStandaloneTab(player);
        effects.quit(id);
    }

    /** Despawns displays in the origin world before the next companion update. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        visuals.quit(event.getPlayer().getUniqueId());
    }

    private void join(Player player) {
        UUID id = player.getUniqueId();
        if (player.getPersistentDataContainer().getOrDefault(hideKey, PersistentDataType.BYTE, (byte) 0) != 0) {
            hidesOthers.add(id);
        }
        loadouts.join(id);
        if (!api.standalone()) {
            // Velocity may publish this player's destination just after the backend joins them.
            for (long delay : List.of(20L, 100L)) {
                getServer().getScheduler().runTaskLater(this, () -> {
                    if (getServer().getPlayer(id) == player && loadouts.snapshot(id) == null && !loadouts.busy(id)) {
                        loadouts.refresh(id, false);
                    }
                }, delay);
            }
        }
    }

    private boolean togglePrivacy(Player player) {
        UUID id = player.getUniqueId();
        var data = player.getPersistentDataContainer();
        if (hidesOthers.add(id)) {
            data.set(hideKey, PersistentDataType.BYTE, (byte) 1);
            visuals.hideFrom(player);
            return true;
        }
        hidesOthers.remove(id);
        data.remove(hideKey);
        return false;
    }

    private void tick() {
        int tick = Bukkit.getCurrentTick();
        visuals.tick(tick);
        effects.tick(tick);
        boolean second = tick % 20 == 0;
        if (tick % settings.refreshTicks() == 0) refreshOffers();
        boolean lobby = lobby();
        for (Player player : getServer().getOnlinePlayers()) {
            UUID id = player.getUniqueId();
            int phase = tick + player.getEntityId();
            if (phase % settings.followTicks() == 0) {
                visuals.companion(player, lobby ? loadouts.equipped(id, catalog, Slot.PET) : null);
            }
            if (lobby && phase % settings.frameTicks() == 0) effects.walk(player);
            if (!second) continue;
            if (api.standalone()) {
                if (!composedIdentity) identity.updateStandaloneTab(player);
            } else if (Math.floorMod(id.hashCode(), settings.refreshTicks() / 20)
                == Math.floorMod(tick / 20, settings.refreshTicks() / 20)) {
                loadouts.refresh(id, false);
            }
        }
    }

    private boolean lobby() {
        return api.context().kind() == ServerKind.SERVER_KIND_LOBBY;
    }

    private double sampleTps() {
        double mspt = getServer().getAverageTickTime();
        double tps = getServer().getTPS()[0];
        return mspt <= 0 ? tps : Math.min(tps, 1000 / mspt);
    }

    private void commands() {
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var root = Commands.literal("cosmetics").requires(source -> source.getSender() instanceof Player)
                .executes(context -> wardrobe.open((Player) context.getSource().getSender()));
            root.then(Commands.literal("visibility").executes(context -> wardrobe.toggle((Player) context.getSource().getSender())));
            root.then(Commands.literal("gadget")
                .executes(context -> wardrobe.activate((Player) context.getSource().getSender(), Slot.GADGET)));
            root.then(Commands.literal("emote")
                .executes(context -> wardrobe.activate((Player) context.getSource().getSender(), Slot.EMOTE)));
            event.registrar().register(root.build(), null, List.of("wardrobe"));
        });
    }

    private void subscribe() {
        try {
            var events = api.events();
            for (String subject : List.of(EconomyClient.LOADOUT_SUBJECT, EconomyClient.ENTITLEMENT_SUBJECT)) {
                var subscription = events.subscribe(subject, EconomyPlayerChangedEvent.parser(), this::changed);
                subscriptions.add(subscription);
                Schedulers.onMain(this, subscription.ready(), (ignored, failure) -> {
                    if (failure != null) loadFailed(failure);
                });
            }
        } catch (RuntimeException failure) {
            getLogger().warning("Economy events unavailable; the wardrobe will refresh on the interval: " + failure.getMessage());
        }
    }

    private void changed(EconomyPlayerChangedEvent event) {
        UUID player;
        try {
            player = UUID.fromString(event.getPlayerUuid());
        } catch (IllegalArgumentException invalid) {
            return;
        }
        Schedulers.sync(this, () -> loadouts.refresh(player, true));
    }

    private EconomyPrice price(Catalog.Item item) {
        return api.standalone() ? EconomyPrice.newBuilder().setCoins(item.coins()).setGems(item.gems()).build()
            : offers.get(item.id());
    }

    private void refreshOffers() {
        if (fetchingOffers || !(provider instanceof EconomyOwnership economy)) return;
        fetchingOffers = true;
        var read = CompletableFuture.supplyAsync(economy::offers, worker).thenCompose(future -> future);
        Schedulers.onMain(this, read, (result, failure) -> {
            fetchingOffers = false;
            offers = failure == null ? result : Map.of();
            if (failure != null && (nextCatalogLog == 0 || System.nanoTime() - nextCatalogLog >= 0)) {
                nextCatalogLog = System.nanoTime() + Duration.ofMinutes(1).toNanos();
                getLogger().warning("Cosmetic store prices unavailable: " + cause(failure).getMessage());
            }
        });
    }

    private void loadFailed(Throwable failure) {
        long now = System.nanoTime();
        if (nextLog != 0 && now - nextLog < 0) return;
        nextLog = now + Duration.ofMinutes(1).toNanos();
        getLogger().warning("Cosmetic loadout unavailable: " + cause(failure).getMessage());
    }

    private static Throwable cause(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }

    private Catalog readCatalog() {
        var file = new File(getDataFolder(), "catalog.yml");
        if (!file.isFile()) saveResource("catalog.yml", false);
        var yaml = new YamlConfiguration();
        try {
            yaml.load(file);
        } catch (IOException | InvalidConfigurationException error) {
            throw new IllegalStateException("Could not load catalog.yml", error);
        }
        return Catalog.load(yaml);
    }
}

package us.jcedeno.nexus.lobby;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.client.economy.EconomyClient;
import us.jcedeno.nexus.client.social.SocialClient;
import us.jcedeno.nexus.client.progression.ProgressionClient;
import us.jcedeno.nexus.client.growth.GrowthClient;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.plan.PlanPause;
import us.jcedeno.nexus.proto.v1.Server;

/** Wires the Nexus lobby runtime, interface adapters and Paper event listeners. */
public final class LobbyPlugin extends JavaPlugin {
    NexusApi api;
    LobbyBackend backend;
    LobbyUi ui;
    LobbyNetwork network;
    LobbyPlayers players;
    LobbyIdentity identity;
    LobbyTransfers transfers;
    LobbyLink link;
    ServerDirectoryMenus directory;
    ServerForms forms;
    ServerManagement management;
    GameMenus games;
    PlayerMenus playerMenus;
    LobbyWorld world;
    LobbyDisplays displays;
    private EconomyClient economyClient;
    private SocialClient socialClient;
    private ProgressionClient progressionClient;
    private GrowthClient growthClient;
    StoreMenus store;
    ProgressionMenus progression;
    RewardMenus rewards;
    SocialMenus social;
    LobbyPreferences preferences;
    LobbyParkour parkour;
    TournamentMenus tournaments;
    private long nextNetworkPoll;
    private long nextTransferPoll;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        api = NexusApi.get();
        api.messages().registerBundle(this);
        backend = LobbyBackend.connect(api);
        ui = new LobbyUi(this, api);
        network = new LobbyNetwork(this, backend);
        players = new LobbyPlayers(this);
        link = LobbyLink.connect(this);
        identity = new LobbyIdentity(this);
        transfers = new LobbyTransfers(this);
        directory = new ServerDirectoryMenus(this);
        forms = new ServerForms(this);
        management = new ServerManagement(this);
        games = new GameMenus(this);
        playerMenus = new PlayerMenus(this);
        boolean standalone = backend.standalone();
        var access = standalone ? null : ControlPlaneAccess.fromEnvironment(System.getenv());
        if (access != null) {
            economyClient = new EconomyClient(access.url(), access.token());
            socialClient = SocialClient.connect(access.url(), access.token());
            progressionClient = new ProgressionClient(access.url(), access.token());
            growthClient = new GrowthClient(access.url(), access.token());
        }
        var demoStore = standalone ? new StoreBackend.Standalone() : null;
        store = new StoreMenus(this, standalone ? demoStore : new StoreBackend.Managed(economyClient));
        progression = new ProgressionMenus(this, standalone ? new ProgressionBackend.Standalone(demoStore)
            : new ProgressionBackend.Managed(progressionClient));
        rewards = new RewardMenus(this, standalone ? new RewardMenus.Standalone(demoStore) : new RewardMenus.Managed(growthClient));
        social = new SocialMenus(this, socialClient);
        world = new LobbyWorld(this);
        parkour = new LobbyParkour(this, access);
        preferences = new LobbyPreferences(this);
        displays = new LobbyDisplays(this);
        tournaments = new TournamentMenus(this, access);

        getServer().getMessenger().registerOutgoingPluginChannel(this, LobbyTransfers.CHANNEL);
        getServer().getPluginManager().registerEvents(world, this);
        getServer().getPluginManager().registerEvents(displays, this);
        getServer().getPluginManager().registerEvents(social, this);
        getServer().getPluginManager().registerEvents(parkour, this);
        network.subscribe(transfers::lifecycle, players::assignment);
        new LobbyCommands(this).register();
        getServer().getOnlinePlayers().forEach(world::join);
        getServer().getScheduler().runTaskTimer(this, this::tick, 1, 20);
    }

    @Override
    public void onDisable() {
        LobbyBackend transport = backend;
        LobbyNetwork subscription = network;
        LobbyLink auth = link;
        EconomyClient economy = economyClient;
        SocialClient socialConnection = socialClient;
        ProgressionClient progressionConnection = progressionClient;
        GrowthClient growthConnection = growthClient;
        LobbyPreferences lobbyPreferences = preferences;
        try (transport; subscription; auth; economy; socialConnection; progressionConnection; growthConnection; lobbyPreferences) {
            if (api != null) api.menus().closeAll();
            if (displays != null) displays.reset();
            if (tournaments != null) tournaments.close();
            if (parkour != null) parkour.close();
            if (world != null) world.stop();
            getServer().getMessenger().unregisterOutgoingPluginChannel(this);
        }
    }

    void reloadLobby() {
        reloadConfig();
        api.messages().registerBundle(this);
        api.menus().closeAll();
        for (Player player : getServer().getOnlinePlayers()) {
            ui.forgetDialog(player);
            player.closeDialog();
        }
        ui.reload();
        world.reload();
        displays.reload();
        parkour.reload();
        preferences.watchCourse();
        nextNetworkPoll = 0;
        nextTransferPoll = 0;
        network.invalidateDirectory();
    }

    void wardrobe(Player player) {
        if (getServer().getPluginManager().isPluginEnabled("NexusCosmetics")) {
            player.performCommand("cosmetics");
        } else {
            ui.say(player, "store.wardrobe-unavailable");
        }
    }

    void main(Runnable continuation) {
        if (!isEnabled()) return;
        try {
            getServer().getScheduler().runTask(this, continuation);
        } catch (org.bukkit.plugin.IllegalPluginAccessException error) {
            if (isEnabled()) throw error;
        }
    }

    <T> void receive(Player player, CompletableFuture<T> future, Consumer<T> success, Consumer<Throwable> failure) {
        var session = players.session(player);
        if (session == null) return;
        future.whenComplete((value, error) -> main(() -> {
            if (!player.isOnline() || players.session(player) != session) return;
            if (error == null) success.accept(value);
            else failure.accept(error);
        }));
    }

    <T> boolean mutate(Player player, Supplier<CompletableFuture<T>> call, Consumer<T> success, Consumer<Throwable> failure) {
        var session = players.session(player);
        if (session == null || session.mutation) {
            ui.say(player, "nav.busy");
            return false;
        }
        session.mutation = true;
        CompletableFuture<T> future;
        try {
            future = call.get();
        } catch (RuntimeException error) {
            future = CompletableFuture.failedFuture(error);
        }
        receive(player, future, result -> {
            session.mutation = false;
            network.invalidateDirectory();
            success.accept(result);
        }, error -> {
            session.mutation = false;
            failure.accept(error);
        });
        return true;
    }

    void error(Player player, Throwable failure) {
        Throwable error = cause(failure);
        ui.sound(player, "error");
        if (error instanceof NexusRpcException rpc) {
            String code = rpc.code();
            String detail = rpc.getMessage();
            switch (code) {
                case "resource_exhausted" -> ui.say(player, "error.quota", "detail", detail);
                case "permission_denied" -> ui.say(player, detail != null && detail.contains("plan")
                    ? "error.plan" : "error.permission");
                case "unimplemented" -> ui.say(player, "error.unimplemented");
                case "invalid_argument", "already_exists", "failed_precondition", "not_found" ->
                    ui.say(player, "error.details", "detail", detail == null ? code : detail);
                default -> ui.say(player, "error.unavailable");
            }
        } else {
            getLogger().log(Level.WARNING, "Lobby operation failed", error);
            ui.say(player, "error.unavailable");
        }
    }

    /**
     * Explains that a server cannot start because its owner's plan no longer covers it. The owner also gets
     * the configured upgrade page, or a pointer to the in-game plan menu when no link is configured.
     */
    void paused(Player player, Server server) {
        ui.sound(player, "error");
        network.invalidateDirectory();
        if (!server.getOwnerUuid().equals(LobbyPlayers.id(player))) {
            ui.say(player, "paused.other", "server", server.getDisplayName());
            return;
        }
        ui.say(player, "paused.owner", "server", server.getDisplayName());
        PlanPause.upgradeLink(getConfig().getString("plans.upgrade-url", "")).ifPresentOrElse(
            url -> player.sendMessage(ui.text(player, "paused.upgrade").clickEvent(ClickEvent.openUrl(url))
                .hoverEvent(HoverEvent.showText(ui.text(player, "paused.upgrade-help", "url", url)))),
            () -> ui.say(player, "paused.plans"));
    }

    static Throwable cause(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
        return error;
    }

    private void tick() {
        long now = System.nanoTime();
        network.applyHeartbeats();
        if (now >= nextNetworkPoll) {
            nextNetworkPoll = nextPoll(now, "refresh.network-seconds", 5);
            network.poll();
        }
        if (now >= nextTransferPoll) {
            nextTransferPoll = nextPoll(now, "refresh.transfer-seconds", 3);
            transfers.poll();
        }
        players.economyChanged(network.drainEconomyChanges());
        players.poll();
        link.prune();
        world.tick();
        displays.tick();
        tournaments.tick(now);
    }

    private long nextPoll(long now, String path, int fallback) {
        return now + java.util.concurrent.TimeUnit.SECONDS.toNanos(Math.max(1, getConfig().getLong(path, fallback)));
    }
}

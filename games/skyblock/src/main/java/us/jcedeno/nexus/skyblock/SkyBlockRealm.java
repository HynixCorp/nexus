package us.jcedeno.nexus.skyblock;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.WeatherType;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.status.SessionReporter;
import us.jcedeno.nexus.proto.v1.GameState;

final class SkyBlockRealm implements AutoCloseable {
    record Zone(int slot, boolean trial) {}
    private record PendingScan(Scan key, UUID actor) {}
    private record Scan(int slot, int x, int z) {
        String key() { return x + ":" + z; }
    }

    final JavaPlugin plugin;
    final NexusApi api;
    final RealmConfig config;
    final RealmWorld terrain;
    final MarketItems items;
    final Trials trials;
    private final RealmStore store;
    private final SessionReporter reporter;
    private final NamespacedKey worldKey;
    private final Map<Integer, Island> plots = new HashMap<>();
    private final Map<UUID, Island> membership = new HashMap<>();
    private final Map<Scan, UUID> dirtyChunks = new LinkedHashMap<>();
    private final HashSet<Scan> scanning = new HashSet<>();
    private final Map<UUID, Long> sessionHour = new HashMap<>();
    private final Map<UUID, Long> teleports = new HashMap<>();
    private final List<Runnable> receipts = new ArrayList<>();
    private CompletableFuture<Void> writing;
    private List<Runnable> inFlight = List.of();
    private long nextTeleport;
    private long tick;
    private boolean dirty;
    private boolean failed;
    private boolean loaded;
    RealmState state;

    SkyBlockRealm(JavaPlugin plugin, NexusApi api, RealmConfig config, SessionReporter reporter) {
        this.plugin = plugin;
        this.api = api;
        this.config = config;
        this.reporter = reporter;
        terrain = new RealmWorld(config);
        store = new RealmStore(terrain.world.getWorldFolder().toPath().resolve("nexus-skyblock.json"));
        worldKey = new NamespacedKey(plugin, "realm_initialized");
        items = new MarketItems(new NamespacedKey(plugin, "inventory_revision"));
        trials = new Trials(this);
    }

    void start() {
        api.status().openSlots(0);
        var loadedState = store.load();
        var loadedLobby = terrain.world.getChunkAtAsync(terrain.location(terrain.home(0)));
        loadedState.thenCombine(loadedLobby, Startup::new).whenComplete((startup, failure) -> main(() -> {
            if (failure != null) {
                fail(failure);
                return;
            }
            try {
                initialize(startup);
            } catch (RuntimeException e) {
                fail(e);
            }
        }));
        Bukkit.getScheduler().runTaskTimer(plugin, this::cycle, 1, 1);
    }

    private record Startup(RealmState state, Chunk lobby) {}

    private void initialize(Startup startup) {
        state = startup.state;
        var data = terrain.world.getPersistentDataContainer();
        if (state == null) {
            if (data.has(worldKey)) throw new IllegalStateException("SkyBlock world is missing its realm ledger");
            state = new RealmState(config.grid(), config.world());
        } else if (!state.grid.equals(config.grid()) || !state.world.equals(config.world())) {
            throw new IllegalStateException("Stored SkyBlock world and grid differ from config");
        }
        state.islands.values().forEach(island -> {
            if (!config.starters().containsKey(island.season)) {
                throw new IllegalStateException("Missing SkyBlock starter " + island.season);
            }
            plots.put(island.slot, island);
            membership.put(island.owner, island);
            island.roster.keySet().forEach(member -> membership.put(member, island));
        });
        terrain.lobby(startup.lobby);
        startup.lobby.addPluginChunkTicket(plugin);
        changed(() -> {
            data.set(worldKey, org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
            loaded = true;
            for (Chunk chunk : terrain.world.getLoadedChunks()) loaded(chunk);
            api.status().gameState(GameState.GAME_STATE_IN_GAME);
            api.status().openSlots(api.context().maxPlayers() - Bukkit.getOnlinePlayers().size());
            api.status().metadata("mode", "realm");
            Bukkit.getOnlinePlayers().forEach(this::join);
        });
    }

    boolean ready() {
        return loaded && !failed;
    }

    boolean lagging() {
        return Bukkit.getTPS()[0] < config.minTps() || Bukkit.getAverageTickTime() > 55;
    }

    void main(Runnable task) {
        if (!plugin.isEnabled()) return;
        if (Bukkit.isPrimaryThread()) task.run();
        else Bukkit.getScheduler().runTask(plugin, task);
    }

    Island island(UUID player) {
        return membership.get(player);
    }

    Island island(int slot) {
        return plots.get(slot);
    }

    Island named(String name) {
        var online = Bukkit.getPlayerExact(name);
        if (online != null) return island(online.getUniqueId());
        try {
            UUID id = UUID.fromString(name);
            Island direct = state.islands.get(id);
            return direct == null ? island(id) : direct;
        } catch (IllegalArgumentException ignored) {
            var cached = Bukkit.getOfflinePlayerIfCached(name);
            return cached == null ? null : island(cached.getUniqueId());
        }
    }

    void associate(Island island, UUID player) {
        membership.put(player, island);
    }

    void dissociate(UUID player) {
        membership.remove(player);
        Player online = Bukkit.getPlayer(player);
        if (online != null && !admitted(online, online.getLocation())) lobby(online);
    }

    Island create(UUID owner) {
        var island = new Island(owner, state.allocate(), season(), now() + config.reset().toMillis());
        plots.put(island.slot, island);
        state.islands.put(island.id, island);
        associate(island, owner);
        return island;
    }

    void reset(Island island) {
        int slot = state.allocate();
        int previous = island.slot;
        plots.remove(previous);
        trials.retire(previous);
        dirtyChunks.keySet().removeIf(scan -> scan.slot == previous);
        island.reset(slot, season(), now() + config.reset().toMillis());
        plots.put(slot, island);
        for (Player player : terrain.world.getPlayers()) {
            var at = player.getLocation();
            if (terrain.grid.slotAt(at.getBlockX(), at.getBlockZ()) == previous) lobby(player);
        }
    }

    private String season() {
        return config.season(Instant.ofEpochMilli(now()).atOffset(ZoneOffset.UTC).getMonth());
    }

    Zone zone(Location at) {
        if (!terrain.owns(at)) return null;
        int x = at.getBlockX();
        int z = at.getBlockZ();
        int slot = terrain.grid.slotAt(x, z);
        if (slot == 0 && terrain.grid.contains(0, RealmWorld.LOBBY_RADIUS, x, z)) return new Zone(0, false);
        Island island = plots.get(slot);
        if (island == null) return null;
        if (terrain.grid.contains(slot, island.radius(config), x, z)) return new Zone(slot, false);
        return terrain.trialContains(slot, x, z) ? new Zone(slot, true) : null;
    }

    boolean admitted(Player player, Location at) {
        if (!ready() || at.getY() < terrain.world.getMinHeight() + 8) return false;
        Zone zone = zone(at);
        if (zone == null) return false;
        if (zone.slot == 0) return true;
        Island island = plots.get(zone.slot);
        UUID id = player.getUniqueId();
        if (zone.trial) return island.role(id).progresses() && trials.open(island);
        return island.admits(id);
    }

    Island buildIsland(Player player, Location at) {
        if (!ready() || items.locked(player)) return null;
        Zone zone = zone(at);
        if (zone == null || zone.trial || zone.slot == 0) return null;
        Island island = plots.get(zone.slot);
        return island.role(player.getUniqueId()).builds() ? island : null;
    }

    Island mutable(Block block) {
        if (!ready()) return null;
        Zone zone = zone(block.getLocation());
        if (zone == null || zone.trial || zone.slot == 0) return null;
        Island island = plots.get(zone.slot);
        return terrain.fixed(block, island) ? null : island;
    }

    void join(Player player) {
        if (!ready()) return;
        UUID id = player.getUniqueId();
        items.recover(player, state.checkpoints.get(id));
        if (admitted(player, player.getLocation())) climate(player, zone(player.getLocation()));
        else {
            Island island = membership.get(id);
            if (island == null) lobby(player);
            else home(player, island);
        }
        send(player, "welcome");
    }

    boolean travelling(Player player) {
        return teleports.containsKey(player.getUniqueId());
    }

    void quit(Player player) {
        teleports.remove(player.getUniqueId());
    }

    void lobby(Player player) {
        travel(player, null, terrain.home(0), false);
    }

    void home(Player player, Island island) {
        travel(player, island, island.home == null ? terrain.home(island.slot) : island.home, false);
    }

    void travel(Player player, Island island, PlotGrid.Point point, boolean trial) {
        var destination = terrain.location(point);
        int slot = island == null ? 0 : island.slot;
        UUID id = player.getUniqueId();
        long request = ++nextTeleport;
        teleports.put(id, request);
        Location initial = terrain.location(trial ? terrain.trial(slot) : terrain.home(slot));
        terrain.world.getChunkAtAsync(initial).whenComplete((chunk, failure) -> main(() -> {
            if (!currentTravel(player, request, island, slot, destination)) {
                teleports.remove(id, request);
                return;
            }
            if (failure != null) {
                teleports.remove(id, request);
                send(player, "travel-failed");
                return;
            }
            if (island == null) terrain.lobby(chunk);
            else if (trial) terrain.chamber(chunk, slot);
            else {
                terrain.starter(chunk, island, config.starters().get(island.season));
                mark(island, chunk.getX(), chunk.getZ(), null);
            }
            if (initial.getBlockX() >> 4 == destination.getBlockX() >> 4
                && initial.getBlockZ() >> 4 == destination.getBlockZ() >> 4) {
                finishTravel(player, request, island, slot, destination, initial);
                return;
            }
            terrain.world.getChunkAtAsync(destination, false).whenComplete((target, problem) -> main(() ->
                finishTravel(player, request, island, slot, target == null || problem != null ? initial : destination, initial)));
        }));
    }

    private boolean currentTravel(Player player, long request, Island island, int slot, Location destination) {
        return player.isOnline() && teleports.getOrDefault(player.getUniqueId(), -1L) == request
            && (island == null || island.slot == slot) && admitted(player, destination);
    }

    private void finishTravel(Player player, long request, Island island, int slot, Location destination, Location fallback) {
        if (!currentTravel(player, request, island, slot, destination)) {
            teleports.remove(player.getUniqueId(), request);
            return;
        }
        teleports.remove(player.getUniqueId(), request);
        if (!ready() || items.locked(player)) return;
        var target = terrain.safe(destination) ? destination : fallback;
        // Both the destination and the permanent return pad are already loaded.
        if (!player.teleport(target)) send(player, "travel-failed");
        else {
            if (slot != 0 && zone(target).trial) trials.arrived(island);
            player.setFallDistance(0);
            climate(player, zone(target));
            send(player, slot == 0 ? "at-lobby" : zone(target).trial ? "at-trial" : "at-island", value("slot", slot));
        }
    }

    void climate(Player player, Zone zone) {
        Island island = zone == null || zone.trial ? null : plots.get(zone.slot);
        switch (island == null ? Island.Time.WORLD : island.time) {
            case WORLD -> player.resetPlayerTime();
            case DAY -> player.setPlayerTime(1000, false);
            case NIGHT -> player.setPlayerTime(13000, false);
        }
        switch (island == null ? Island.Weather.WORLD : island.weather) {
            case WORLD -> player.resetPlayerWeather();
            case CLEAR -> player.setPlayerWeather(WeatherType.CLEAR);
            case RAIN -> player.setPlayerWeather(WeatherType.DOWNFALL);
        }
    }

    void settingsChanged(Island island) {
        for (Player player : terrain.world.getPlayers()) {
            Zone zone = zone(player.getLocation());
            if (zone == null || zone.slot != island.slot) continue;
            if (!admitted(player, player.getLocation())) lobby(player);
            else climate(player, zone);
        }
    }

    void loaded(Chunk chunk) {
        if (!ready() || chunk.getWorld() != terrain.world) return;
        int x = chunk.getX() * 16;
        int z = chunk.getZ() * 16;
        int slot = terrain.grid.slotAt(x + 8, z + 8);
        Island island = plots.get(slot);
        if (island == null) return;
        var center = terrain.grid.center(slot);
        int radius = island.radius(config);
        if (x <= center.x() + radius && x + 15 >= center.x() - radius
            && z <= center.z() + radius && z + 15 >= center.z() - radius) {
            mark(island, chunk.getX(), chunk.getZ(), null);
        }
    }

    void mark(Island island, Block block, UUID actor) {
        mark(island, block.getX() >> 4, block.getZ() >> 4, actor);
    }

    private void mark(Island island, int x, int z, UUID actor) {
        var scan = new Scan(island.slot, x, z);
        if (actor != null || !dirtyChunks.containsKey(scan)) dirtyChunks.put(scan, actor);
    }

    boolean valued(Island island) {
        return dirtyChunks.keySet().stream().noneMatch(scan -> scan.slot == island.slot)
            && scanning.stream().noneMatch(scan -> scan.slot == island.slot);
    }

    void placed(Island island, Player player, int amount) {
        island.placed += amount;
        stat(player.getUniqueId(), "blocks_placed", amount);
        changed();
    }

    void stat(UUID id, String key, long amount) {
        long hour = now() / 3_600_000;
        if (!Long.valueOf(hour).equals(sessionHour.put(id, hour))) reporter.add(id, "games_played", 1);
        reporter.add(id, key, amount);
    }

    private void scan() {
        int limit = config.scans() - scanning.size();
        if (limit <= 0 || dirtyChunks.isEmpty()) return;
        var work = new ArrayList<PendingScan>(limit);
        var entries = dirtyChunks.entrySet().iterator();
        while (work.size() < limit && entries.hasNext()) {
            var entry = entries.next();
            Scan key = entry.getKey();
            if (scanning.contains(key)) continue;
            UUID actor = entry.getValue();
            entries.remove();
            if (plots.containsKey(key.slot)) {
                scanning.add(key);
                work.add(new PendingScan(key, actor));
            }
        }
        for (var job : work) {
            Scan key = job.key;
            UUID actor = job.actor;
            Island island = plots.get(key.slot);
            if (terrain.world.isChunkLoaded(key.x, key.z)) {
                count(terrain.world.getChunkAt(key.x, key.z), island, key, actor);
            } else {
                terrain.world.getChunkAtAsync(key.x, key.z, false).whenComplete((chunk, failure) -> main(() -> {
                    if (failure != null || chunk == null || plots.get(key.slot) != island) {
                        scanning.remove(key);
                        if (failure != null && plots.get(key.slot) == island) mark(island, key.x, key.z, actor);
                        return;
                    }
                    count(chunk, island, key, actor);
                }));
            }
        }
    }

    private void count(Chunk chunk, Island island, Scan key, UUID actor) {
        var snapshot = chunk.getChunkSnapshot(false, false, false);
        int radius = island.radius(config);
        int min = terrain.world.getMinHeight();
        int max = terrain.world.getMaxHeight();
        CompletableFuture.supplyAsync(() -> terrain.count(snapshot, min, max, key.slot, radius, config.values()))
            .whenComplete((value, failure) -> main(() -> {
                scanning.remove(key);
                if (plots.get(key.slot) != island) return;
                if (failure != null) {
                    fail(failure);
                    return;
                }
                if (dirtyChunks.containsKey(key)) {
                    if (actor != null && dirtyChunks.get(key) == null) mark(island, key.x, key.z, actor);
                    return;
                }
                long before = island.level(config);
                if (!value.blocks().equals(island.chunks.get(key.key()))) {
                    island.chunks.put(key.key(), value.blocks());
                    changed();
                }
                String prefix = key.key() + "/";
                boolean removed = island.devices.removeIf(device -> device.startsWith(prefix) && !value.devices().contains(device));
                if (island.devices.addAll(value.devices()) || removed) changed();
                long level = island.level(config);
                if (actor != null && island.role(actor).progresses() && level > before && level > island.reportedLevel) {
                    long delta = level - island.reportedLevel;
                    island.reportedLevel = level;
                    stat(actor, "skyblock_island_level", delta);
                    changed();
                }
            }));
    }

    private void cycle() {
        if (failed) return;
        tick++;
        if (writing != null && writing.isDone()) {
            try {
                writing.join();
            } catch (RuntimeException failure) {
                fail(failure);
                return;
            }
            writing = null;
            var committed = inFlight;
            inFlight = List.of();
            committed.forEach(Runnable::run);
        }
        if (writing == null && dirty && (!receipts.isEmpty() || tick % 20 == 0)) {
            queueCheckpoint();
        }
        if (!ready()) return;
        if (tick % 20 == 0) {
            api.status().openSlots(Math.max(0, api.context().maxPlayers() - Bukkit.getOnlinePlayers().size()));
            trials.tick();
        }
        if (tick % 5 == 0) scan();
        if (!lagging() && tick % 2 == 0) generators();
    }

    CompletableFuture<Void> checkpointForSnapshot() {
        if (!ready()) return CompletableFuture.failedFuture(new IllegalStateException("SkyBlock ledger unavailable"));
        if (dirty) queueCheckpoint();
        return writing == null ? CompletableFuture.completedFuture(null) : writing;
    }

    private void queueCheckpoint() {
        var committed = new ArrayList<>(inFlight);
        committed.addAll(receipts);
        inFlight = committed;
        receipts.clear();
        dirty = false;
        var next = store.write(state.snapshot());
        writing = writing == null ? next : CompletableFuture.allOf(writing, next);
    }

    private void generators() {
        var active = new HashSet<Integer>();
        for (Player player : terrain.world.getPlayers()) {
            Zone zone = zone(player.getLocation());
            if (zone == null || zone.trial || zone.slot == 0 || !active.add(zone.slot)) continue;
            Island island = plots.get(zone.slot);
            var center = terrain.grid.center(island.slot);
            if (tick % config.tier(RealmConfig.Upgrade.GENERATOR, island.generator).value() < 2
                && terrain.world.isChunkLoaded(center.x() >> 4, center.z() >> 4)) {
                generate(island, false);
                if (island.generator + 1 >= config.basaltTier()) generate(island, true);
            }
        }
    }

    private void generate(Island island, boolean basalt) {
        var block = terrain.generator(island, basalt);
        if (!block.getType().isAir()) return;
        block.setType(basalt ? Material.BASALT : Material.COBBLESTONE, false);
        mark(island, block, null);
    }

    void changed() {
        dirty = true;
    }

    void changed(Runnable receipt) {
        dirty = true;
        receipts.add(receipt);
    }

    void recoverMarket(UUID id, RealmState.Checkpoint checkpoint) {
        var online = Bukkit.getPlayer(id);
        if (online == null) {
            items.release(id, checkpoint);
        } else {
            items.confirm(online, checkpoint);
            if (!admitted(online, online.getLocation()) && !travelling(online)) lobby(online);
        }
    }

    void deliver(UUID id, Map<Material, Integer> rewards) {
        rewards.entrySet().stream().sorted(Map.Entry.comparingByKey(java.util.Comparator.comparing(Material::name)))
            .forEach(entry -> state.deliver(id, MarketItems.encode(ItemStack.of(entry.getKey(), entry.getValue()))));
    }

    void audit(String action, UUID actor, long listing, long coins) {
        state.log(new RealmState.Audit(now(), action, actor, null, listing, coins), config.logEntries());
    }

    void send(Player player, String key, TagResolver... values) {
        if (player.isOnline()) player.sendMessage(api.messages().translate(player, "nexusskyblock:skyblock." + key, values));
    }

    static TagResolver value(String name, Object value) {
        return Placeholder.unparsed(name, String.valueOf(value));
    }

    static TagResolver name(Player player) {
        return Placeholder.component("player", player.displayName());
    }

    static long now() {
        return System.currentTimeMillis();
    }

    private void fail(Throwable failure) {
        failed = true;
        api.status().openSlots(0);
        plugin.getLogger().log(Level.SEVERE, "SkyBlock could not safely read or save its realm ledger", failure);
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.kick(api.messages().translate(player, "nexusskyblock:skyblock.unavailable"));
        }
        Bukkit.shutdown();
    }

    @Override
    public void close() {
        try {
            if (state != null && !failed) {
                if (writing != null) writing.join();
                if (dirty) store.write(state.snapshot()).join();
            }
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.SEVERE, "SkyBlock shutdown ledger flush failed", failure);
        } finally {
            store.close();
        }
    }
}

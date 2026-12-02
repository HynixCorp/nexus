package us.jcedeno.nexus.lifesteal;

import java.time.*;
import java.util.*;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.persistence.SnapshotPrepareEvent;

/** Seasonal persistent SMP entry point. The realm owns one world generation and one season ledger. */
public final class LifestealPlugin extends JavaPlugin implements Listener {
    Season season;
    private SeasonStore store;
    private volatile boolean unhealthy;
    private volatile Set<UUID> excluded = Set.of();
    private volatile boolean admitted;
    private Component unavailable, eliminated;
    private boolean activeLastTick;
    private final Set<UUID> teleporting = new HashSet<>();
    int initial, cap, revived, natural;
    boolean exile;
    Combat combat;
    Land land;
    Items items;
    InventoryEscrow escrow;
    private final NavigableMap<Long, Double> border = new TreeMap<>();
    private double lastSize;

    @Override public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        api.messages().registerBundle(this);
        unavailable = text(getServer().getConsoleSender(), "loading");
        eliminated = text(getServer().getConsoleSender(), "exile");
        getServer().getPluginManager().registerEvents(this, this);
        try {
            configure(api);
        } catch (RuntimeException configurationError) {
            failed(configurationError);
        }
    }
    private void configure(NexusApi api) {
        var reporter = us.jcedeno.nexus.core.status.SessionReporter.start(this);
        var cfg = getConfig();
        api.context().settings().forEach((k,v) -> {
            if (k.startsWith("lifesteal.") && cfg.get(k.substring("lifesteal.".length())) instanceof String)
                cfg.set(k.substring("lifesteal.".length()), v);
        });
        cap = number("hearts.maximum", 1, 512);
        initial = number("hearts.initial", 1, cap);
        revived = number("hearts.revived", 1, cap);
        natural = number("hearts.natural-loss", 0, cap);
        exile = switch (cfg.getString("hearts.elimination", "spectator")) {
            case "exile" -> true;
            case "spectator" -> false;
            default -> throw new IllegalArgumentException("Invalid hearts.elimination");
        };
        var schedule = Objects.requireNonNull(cfg.getConfigurationSection("season.border"));
        for (String key : schedule.getKeys(false)) {
            double diameter = schedule.getDouble(key);
            if (diameter < 1 || diameter > 59999968) throw new IllegalArgumentException("Invalid border diameter");
            border.put(Long.parseLong(key), diameter);
        }
        if (border.isEmpty() || border.firstKey() != 0L) throw new IllegalArgumentException("Border must start at day 0");
        double previous = 0;
        for (double size : border.values()) {
            if (size < previous) throw new IllegalArgumentException("Shrinking season border");
            previous = size;
        }
        long start = instant("season.starts", now());
        long end = instant("season.ends", start + Duration.ofDays(number("season.duration-days", 1, 3650)).toMillis());
        items = new Items(this);
        land = new Land(this);
        combat = new Combat(this);
        escrow = new InventoryEscrow(this);
        var pm = getServer().getPluginManager();
        pm.registerEvents(land, this);
        pm.registerEvents(combat, this);
        pm.registerEvents(items, this);
        pm.registerEvents(escrow, this);
        var commands = new RealmCommands(this);
        registerCommand("lifesteal", (source, args) -> {
            if (source.getSender() instanceof Player player) commands.run(player, args);
        });
        store = new SeasonStore(getDataFolder().toPath().resolve("season.json"), this::failed);
        store.open(cfg.getString("season.id"), start, end).whenComplete((loaded, error) -> {
            if (error != null) { failed(error); return; }
            if (isEnabled()) getServer().getScheduler().runTask(this, () -> {
                season = loaded;
                season.reporter = reporter::add;
                if (!season.closed) season.members.values().forEach(m -> m.hearts = Math.min(m.hearts, cap));
                activeLastTick = season.active(now());
                save();
                admitted = true;
                tick();
                getServer().getOnlinePlayers().forEach(this::arrive);
                new Chambers(this).seed();
                getServer().getScheduler().runTaskTimer(this, this::tick, 20, 20);
            });
        });
    }

    int number(String key, int min, int max) {
        int v = getConfig().isInt(key) ? getConfig().getInt(key) : min - 1;
        if (v < min || v > max) throw new IllegalArgumentException("Invalid " + key);
        return v;
    }
    private long instant(String key, long fallback) {
        String raw = getConfig().getString(key, "");
        return raw.isBlank() ? fallback : Instant.parse(raw).toEpochMilli();
    }
    long now() { return System.currentTimeMillis(); }
    boolean live() { return ready() && season.active(now()); }
    boolean ready() { return season != null && !unhealthy; }
    boolean playing(Player p) {
        return live() && p.getGameMode() == GameMode.SURVIVAL && member(p) != null && member(p).hearts > 0;
    }
    Season.Member member(Player p) { return season.members.get(p.getUniqueId()); }
    void failed(Throwable ex) {
        unhealthy = true;
        getLogger().log(java.util.logging.Level.SEVERE, "Season ledger unavailable", ex);
        if (isEnabled()) getServer().getScheduler().runTask(this,
            () -> getServer().getOnlinePlayers().forEach(p -> p.kick(text(p, "loading"))));
    }
    void save() {
        if (exile) {
            var ids = new HashSet<UUID>();
            if (!season.closed) season.members.forEach((id, member) -> { if (member.hearts == 0) ids.add(id); });
            excluded = Set.copyOf(ids);
        }
        store.save(season);
    }
    void commitExchange(Runnable applied) {
        store.checkpointForSnapshot(season).whenComplete((unused, error) -> {
            if (error != null) { failed(error); return; }
            if (isEnabled()) getServer().getScheduler().runTask(this, () -> {
                if (ready()) applied.run();
            });
        });
    }

    /** Includes all season changes in an online snapshot. */
    @EventHandler public void prepareSnapshot(SnapshotPrepareEvent event) {
        event.flush(() -> {
            if (!ready()) throw new IllegalStateException("Lifesteal ledger unavailable");
            return store.checkpointForSnapshot(season);
        });
    }

    @EventHandler public void admission(AsyncPlayerPreLoginEvent event) {
        if (!admitted || unhealthy) event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, unavailable);
        else if (excluded.contains(event.getUniqueId())) event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, eliminated);
    }
    Component text(Audience p, String key, TagResolver... args) {
        return NexusApi.get().messages().translate(p, "nexuslifesteal:lifesteal." + key, args);
    }
    void tell(Audience p, String key, TagResolver... args) { p.sendMessage(text(p, key, args)); }
    static TagResolver arg(String key, Object value) { return Placeholder.unparsed(key, String.valueOf(value)); }
    void announce(String key, UUID id) {
        Player subject = Bukkit.getPlayer(id);
        Component name = subject == null ? Component.text(season.members.get(id).name) : display(subject);
        for (var p : getServer().getOnlinePlayers()) tell(p, key, Placeholder.component("name", name));
    }
    Component display(Player subject) {
        Component composed = subject.playerListName();
        return composed == null ? subject.displayName() : composed;
    }
    World world() { return getServer().getWorlds().getFirst(); }
    private void tick() {
        if (!ready()) return;
        if (season.finish(now())) {
            save();
            for (Player p : getServer().getOnlinePlayers()) { tell(p, "ended"); apply(p); }
        }
        double size = border.floorEntry(Math.max(0L, Duration.ofMillis(now() - season.starts).toDays())).getValue();
        if (size != lastSize) {
            var wb = world().getWorldBorder();
            wb.setCenter(world().getSpawnLocation());
            wb.setSize(size);
            lastSize = size;
        }
        boolean active = season.active(now());
        if (!activeLastTick && active) getServer().getOnlinePlayers().forEach(this::arrive);
        activeLastTick = active;
        combat.tick();
    }

    @EventHandler public void join(PlayerJoinEvent e) { arrive(e.getPlayer()); }
    private void arrive(Player p) {
        if (!ready()) { p.kick(text(p, "loading")); return; }
        var existing = member(p);
        if (season.closed && existing == null) { p.setGameMode(GameMode.SPECTATOR); return; }
        if (!season.closed) season.join(p.getUniqueId(), p.getName(), initial, now());
        escrow.recover(p);
        combat.returned(p);
        apply(p);
        save();
    }
    @EventHandler public void respawn(PlayerRespawnEvent e) {
        getServer().getScheduler().runTask(this, () -> { if (e.getPlayer().isOnline() && ready()) apply(e.getPlayer()); });
    }
    void apply(Player p) {
        var m = member(p);
        if (m == null || m.hearts == 0 || !season.active(now())) {
            if (m != null && m.hearts == 0 && exile && !season.closed) p.kick(text(p, "exile"));
            else p.setGameMode(GameMode.SPECTATOR);
            return;
        }
        if (m.needsSpawn && !p.isDead() && teleporting.add(p.getUniqueId())) {
            p.teleportAsync(world().getSpawnLocation()).whenComplete((moved, error) -> {
                teleporting.remove(p.getUniqueId());
                if (Boolean.TRUE.equals(moved)) { m.needsSpawn = false; save(); }
            });
        }
        if (p.getGameMode() == GameMode.SPECTATOR) p.setGameMode(GameMode.SURVIVAL);
        var max = Objects.requireNonNull(p.getAttribute(Attribute.MAX_HEALTH));
        max.setBaseValue(2.0 * Math.min(m.hearts, cap));
        if (!p.isDead() && p.getHealth() > max.getValue()) p.setHealth(max.getValue());
    }
    @Override public void onDisable() {
        if (combat != null) combat.close();
        if (store != null) {
            if (ready()) save();
            store.close();
        }
    }
}

package us.jcedeno.nexus.uhc.world;

import static us.jcedeno.nexus.uhc.config.Rule.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.UUID;
import java.util.stream.Stream;
import org.bukkit.Bukkit;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.World.Environment;
import org.bukkit.WorldCreator;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.uhc.config.UhcSettings;

/** Owns the temporary dimensions of one match. */
public final class MatchWorlds {
    private final Plugin plugin;
    private final World lobby;
    private final UhcSettings rules;
    private final long seed;
    private final String name;
    private final EnumMap<Environment, World> worlds = new EnumMap<>(Environment.class);
    private final List<Environment> pending = new ArrayList<>();
    private final Map<UUID, CompletableFuture<Boolean>> evacuations = new HashMap<>();
    private final List<CompletableFuture<Void>> deletions = new ArrayList<>();
    private final WorldJournal journal;
    private Location center;
    private boolean netherClosed;

    /** Records the lobby used for player evacuation and the match seed. */
    public MatchWorlds(Plugin plugin, World lobby, UhcSettings rules, WorldJournal journal) {
        this(plugin, lobby, rules, journal, "match_" + UUID.randomUUID().toString().replace("-", ""), rules.worldSeed());
    }

    private MatchWorlds(Plugin plugin, World lobby, UhcSettings rules, WorldJournal journal, String name, long seed) {
        this.plugin = plugin;
        this.journal = journal;
        this.lobby = lobby;
        this.rules = rules;
        this.name = name;
        this.seed = seed;
        pending.add(Environment.NORMAL);
        if (rules.enabled(NETHER)) {
            pending.add(Environment.NETHER);
        }
        if (rules.enabled(END)) {
            pending.add(Environment.THE_END);
        }
    }

    /** Creates at most one dimension per tick. Paper requires world registration on the main thread. */
    public boolean createNext() {
        if (pending.isEmpty()) {
            return true;
        }
        Environment environment = pending.removeFirst();
        create(environment);
        return pending.isEmpty();
    }

    private World create(Environment environment) {
        String suffix = switch (environment) {
            case NORMAL -> "";
            case NETHER -> "_nether";
            case THE_END -> "_end";
            default -> throw new IllegalArgumentException("Unsupported environment " + environment);
        };
        String dimension = name + suffix;
        World world = WorldCreator.ofKey(new NamespacedKey(plugin, dimension))
                .environment(environment)
                .seed(seed)
                .createWorld();
        if (world == null) {
            throw new IllegalStateException("Could not create " + dimension);
        }
        worlds.put(environment, world);
        journal.record(relative(world));
        world.setGameRule(GameRules.NATURAL_HEALTH_REGENERATION, rules.enabled(NATURAL_REGEN));
        world.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        world.setGameRule(GameRules.KEEP_INVENTORY, false);
        world.setGameRule(GameRules.LOCATOR_BAR, false);
        world.setGameRule(GameRules.SPECTATORS_GENERATE_CHUNKS, false);
        world.setGameRule(GameRules.RESPAWN_RADIUS, 0);
        var border = world.getWorldBorder();
        border.setCenter(0, 0);
        border.setDamageBuffer(0);
        border.setDamageAmount(rules.number(BORDER_DAMAGE));
        border.setSize(diameter(world, rules.number(BORDER_START)));
        return world;
    }

    /** Stable world identity and the live Paper border at checkpoint time. */
    public Saved snapshot() {
        var dimensions = new EnumMap<Environment, Dimension>(Environment.class);
        worlds.forEach((environment, world) -> dimensions.put(environment, new Dimension(world.getUID(), relative(world))));
        return new Saved(name, seed, dimensions, Position.of(center), netherClosed, overworld().getWorldBorder().getSize());
    }

    /** Reopens only the dimensions whose directories exist inside the level directory. */
    public static MatchWorlds restore(Plugin plugin, World lobby, UhcSettings rules, WorldJournal journal, Saved saved) {
        if (!saved.name().matches("match_[0-9a-f]{32}")) throw new IllegalArgumentException("Invalid match world name");
        var match = new MatchWorlds(plugin, lobby, rules, journal, saved.name(), saved.seed());
        if (!saved.dimensions().keySet().equals(Set.copyOf(match.pending))) {
            throw new IllegalArgumentException("Checkpoint dimensions differ from the saved rules");
        }
        saved.dimensions().values().forEach(dimension -> {
            Path path = levelPath().resolve(dimension.path()).normalize();
            if (path.equals(levelPath()) || !path.startsWith(levelPath()) || !Files.isDirectory(path)) {
                throw new IllegalArgumentException("Missing match world directory " + path);
            }
        });
        for (Environment environment : match.pending) {
            World world = match.create(environment);
            // Paper persists a world's UUID with its level data. A process killed before the first world save
            // reopens the same directory under a new UUID, so the validated path is the identity that counts.
            if (!world.getUID().equals(saved.dimensions().get(environment).uuid())) {
                plugin.getLogger().info("Match dimension " + environment + " was reopened before its level data was "
                        + "saved; unsaved terrain regenerates from the match seed");
            }
        }
        match.pending.clear();
        match.center(saved.center().in(match));
        match.netherClosed = saved.netherClosed();
        match.worlds.values().forEach(world -> world.getWorldBorder().setSize(diameter(world, saved.diameter())));
        return match;
    }

    /** The server directory that contains every world. */
    public static Path levelPath() {
        return Bukkit.getServer().getLevelDirectory().toAbsolutePath().normalize();
    }

    private static String relative(World world) {
        return levelPath().relativize(world.getWorldPath().toAbsolutePath().normalize()).toString();
    }

    /** Deletes directories left by a match that no longer exists, skipping any that a loaded world uses. */
    public static void sweep(Plugin plugin, WorldJournal journal, java.util.Collection<String> owned) {
        Path level = levelPath();
        for (Path orphan : journal.orphans(level, owned)) {
            boolean loaded = Bukkit.getWorlds().stream()
                    .anyMatch(world -> world.getWorldPath().toAbsolutePath().normalize().startsWith(orphan));
            if (loaded) continue;
            String entry = level.relativize(orphan).toString();
            plugin.getLogger().info("Removing orphaned UHC match world " + entry);
            CompletableFuture.runAsync(() -> {
                if (deleteTree(orphan, plugin)) journal.forget(entry);
            });
        }
    }

    /** Location encoded independently of the loaded Bukkit world. */
    public record Position(Environment environment, double x, double y, double z, float yaw, float pitch) {
        public static Position of(Location at) {
            return new Position(at.getWorld().getEnvironment(), at.getX(), at.getY(), at.getZ(), at.getYaw(), at.getPitch());
        }

        public Location in(MatchWorlds match) {
            World world = match.get(environment);
            if (world == null) throw new IllegalArgumentException("Unavailable match dimension " + environment);
            return new Location(world, x, y, z, yaw, pitch);
        }
    }

    public record Dimension(UUID uuid, String path) {}
    public record Saved(String name, long seed, Map<Environment, Dimension> dimensions, Position center,
                        boolean netherClosed, double diameter) {}

    /** Returns the overworld after it has been created. */
    public World overworld() { return worlds.get(Environment.NORMAL); }

    /** Returns the dimension, or null when disabled. */
    public World get(Environment environment) { return worlds.get(environment); }

    /** Whether a location belongs to this match. */
    public boolean owns(World world) { return worlds.containsValue(world); }

    /** The central rally point after terrain preparation. */
    public Location center() { return center.clone(); }

    /** Sets the central rally point after the center chunk is available. */
    public void center(Location location) {
        center = location.clone();
        overworld().setSpawnLocation(center);
    }

    /** Sets an equal effective border across dimensions, accounting for Nether coordinates. */
    public void shrink(int target, int seconds) { shrinkTicks(target, seconds * 20L); }

    /** Continues a border animation from its current diameter for the remaining server ticks. */
    public void shrinkTicks(int target, long ticks) {
        for (World world : worlds.values()) {
            double size = diameter(world, target);
            if (ticks == 0) {
                world.getWorldBorder().setSize(size);
            } else {
                world.getWorldBorder().changeSize(size, ticks);
            }
        }
    }

    private static double diameter(World world, double diameter) {
        return world.getEnvironment() == Environment.NETHER ? diameter / 8.0 : diameter;
    }

    /** Closes portals and returns players on prepared overworld terrain. */
    public void closeNether() { netherClosed = true; }

    /** Whether entry to the match Nether is allowed. */
    public boolean netherOpen() { return get(Environment.NETHER) != null && !netherClosed; }

    /** Force players out before unloading. Retries occur in the caller's ending phase. */
    public boolean unload() {
        var reverse = new ArrayList<>(worlds.values());
        Collections.reverse(reverse);
        for (World world : reverse) {
            if (!world.getPlayers().isEmpty()) {
                for (var player : world.getPlayers()) {
                    evacuations.compute(player.getUniqueId(), (id, pending) -> pending != null && !pending.isDone()
                            ? pending : player.teleportAsync(lobby.getSpawnLocation()));
                }
            } else {
                unload(world);
            }
        }
        evacuations.entrySet().removeIf(entry -> entry.getValue().isDone());
        return worlds.isEmpty() && deletions.stream().allMatch(CompletableFuture::isDone);
    }

    /** Attempts best-effort cleanup when the server or plugin stops. */
    public void shutdown() {
        for (World world : List.copyOf(worlds.values())) {
            if (world.getPlayers().isEmpty()) unload(world);
        }
    }

    private void unload(World world) {
        Path path = world.getWorldPath().toAbsolutePath().normalize();
        Path level = Bukkit.getServer().getLevelDirectory().toAbsolutePath().normalize();
        boolean isolated = !level.startsWith(path) && Bukkit.getWorlds().stream()
                .filter(other -> other != world)
                .noneMatch(other -> other.getWorldPath().toAbsolutePath().normalize().startsWith(path));
        String entry = relative(world);
        if (Bukkit.unloadWorld(world, false)) {
            worlds.remove(world.getEnvironment());
            if (isolated) {
                deletions.add(CompletableFuture.runAsync(() -> {
                    if (deleteTree(path, plugin)) journal.forget(entry);
                }));
            } else {
                journal.forget(entry);
                plugin.getLogger().warning("Retained shared world directory " + path);
            }
        }
    }

    private static boolean deleteTree(Path path, Plugin plugin) {
        if (!Files.exists(path)) return true;
        try (Stream<Path> files = Files.walk(path)) {
            for (Path entry : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
            return true;
        } catch (IOException exception) {
            plugin.getLogger().warning("Could not remove match world " + path + ": " + exception.getMessage());
            return false;
        }
    }

    Plugin plugin() { return plugin; }

    static boolean safeGround(Material material) {
        return material.isOccluding() && !org.bukkit.Tag.LEAVES.isTagged(material)
                && material != Material.MAGMA_BLOCK && material != Material.POWDER_SNOW;
    }
}

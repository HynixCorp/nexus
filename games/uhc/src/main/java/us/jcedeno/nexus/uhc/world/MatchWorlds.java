package us.jcedeno.nexus.uhc.world;

import static us.jcedeno.nexus.uhc.config.Rule.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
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
    private final String name = "match_" + UUID.randomUUID().toString().replace("-", "");
    private final EnumMap<Environment, World> worlds = new EnumMap<>(Environment.class);
    private final List<Environment> pending = new ArrayList<>();
    private Location center;
    private boolean netherClosed;

    /** Records the lobby used for player evacuation and the match seed. */
    public MatchWorlds(Plugin plugin, World lobby, UhcSettings rules) {
        this.plugin = plugin;
        this.lobby = lobby;
        this.rules = rules;
        seed = rules.worldSeed();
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
        return pending.isEmpty();
    }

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
    public void shrink(int target, int seconds) {
        for (World world : worlds.values()) {
            double size = diameter(world, target);
            if (seconds == 0) {
                world.getWorldBorder().setSize(size);
            } else {
                world.getWorldBorder().changeSize(size, seconds * 20L);
            }
        }
    }

    private static double diameter(World world, double diameter) {
        return world.getEnvironment() == Environment.NETHER ? diameter / 8.0 : diameter;
    }

    /** Closes portals and returns players on prepared overworld terrain. */
    public void closeNether() {
        netherClosed = true;
        World nether = get(Environment.NETHER);
        if (nether != null) {
            nether.getPlayers().forEach(p -> p.teleportAsync(center()));
        }
    }

    /** Whether entry to the match Nether is allowed. */
    public boolean netherOpen() { return get(Environment.NETHER) != null && !netherClosed; }

    /** Force players out before unloading. Retries occur in the caller's ending phase. */
    public boolean unload() {
        var reverse = new ArrayList<>(worlds.values());
        Collections.reverse(reverse);
        for (World world : reverse) {
            world.getPlayers().forEach(player -> player.teleport(lobby.getSpawnLocation()));
            Path path = world.getWorldPath();
            if (Bukkit.unloadWorld(world, false)) {
                worlds.remove(world.getEnvironment());
                java.util.concurrent.CompletableFuture.runAsync(() -> deleteTree(path));
            }
        }
        return worlds.isEmpty();
    }

    private void deleteTree(Path path) {
        try (Stream<Path> files = Files.walk(path)) {
            for (Path entry : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
        } catch (IOException exception) {
            plugin.getLogger().warning("Could not remove match world " + path + ": " + exception.getMessage());
        }
    }

    Plugin plugin() { return plugin; }

    static boolean safeGround(Material material) {
        return material.isOccluding() && !org.bukkit.Tag.LEAVES.isTagged(material)
                && material != Material.MAGMA_BLOCK && material != Material.POWDER_SNOW;
    }
}

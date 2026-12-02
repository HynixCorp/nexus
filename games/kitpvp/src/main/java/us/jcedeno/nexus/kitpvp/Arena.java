package us.jcedeno.nexus.kitpvp;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.bukkit.plugin.Plugin;

final class Arena {
    record Room(String id, int centerX, int radius) {
        boolean mixed() { return id.equals("main"); }
        boolean sumo() { return id.equals("sumo"); }
        boolean contains(int x, int z) { return Math.abs(x - centerX) <= radius && Math.abs(z) <= radius; }
    }

    private record Zone(Material surface, Material cover) {}

    final List<Room> rooms;
    final int floor;
    private final int deck;
    private final int deckRadius;
    private final World world;

    Arena(Plugin plugin, ConfigurationSection config, Set<String> kits) {
        floor = Math.clamp(config.getInt("floor-y", 64), 1, 240);
        deck = floor + Math.clamp(config.getInt("spawn-rise", 8), 4, 20);
        deckRadius = Math.clamp(config.getInt("spawn-radius", 4), 2, 6);
        int radius = Math.clamp(config.getInt("radius", 36), 18, 64);
        int sumoRadius = Math.clamp(config.getInt("sumo-radius", 10), deckRadius + 4, radius);
        var generatedRooms = new ArrayList<Room>();
        generatedRooms.add(new Room("main", 0, radius));
        for (String id : config.getStringList("rooms").stream().distinct().toList()) {
            if (!kits.contains(id) || id.equals("main")) throw new IllegalArgumentException("Unknown arena kit " + id);
            generatedRooms.add(new Room(id, generatedRooms.size() * (radius * 2 + 64), id.equals("sumo") ? sumoRadius : radius));
        }
        rooms = List.copyOf(generatedRooms);
        var zones = config.getMapList("zones").stream().map(entry ->
            new Zone(block(entry.get("surface")), block(entry.get("cover")))).toList();
        if (zones.isEmpty()) throw new IllegalArgumentException("KitPvP requires at least one arena zone");
        String name = config.getString("world", "kitpvp_arena");
        if (name == null || !name.matches("kitpvp_[a-z0-9_-]+")) {
            throw new IllegalArgumentException("The dedicated KitPvP world name must begin with kitpvp_");
        }
        world = java.util.Objects.requireNonNull(WorldCreator.name(name).generator(new Generator(zones)).createWorld());
        world.setAutoSave(false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        world.setGameRule(GameRules.NATURAL_HEALTH_REGENERATION, false);
        for (Room room : rooms) {
            world.getChunkAtAsync(room.centerX() >> 4, 0).thenAccept(chunk -> chunk.addPluginChunkTicket(plugin));
        }
    }

    Room main() { return rooms.getFirst(); }
    World world() { return world; }
    Location spawn(Room room) { return new Location(world, room.centerX() + .5, deck + 1, .5, 0, 0); }
    boolean safe(Room room, Location location) {
        return location.getWorld() == world && location.getY() >= deck + .7
            && Math.abs(location.getBlockX() - room.centerX()) <= deckRadius && Math.abs(location.getBlockZ()) <= deckRadius;
    }

    private static Material block(Object name) {
        var material = name instanceof String key ? Material.matchMaterial(key) : null;
        if (material == null || !material.isSolid() || !material.isOccluding() || material.hasGravity()) {
            throw new IllegalArgumentException("Invalid KitPvP arena block " + name);
        }
        return material;
    }

    private final class Generator extends ChunkGenerator {
        private final List<Zone> zones;

        private Generator(List<Zone> zones) { this.zones = zones; }

        @Override public Location getFixedSpawnLocation(World generated, Random random) {
            return new Location(generated, .5, deck + 1, .5);
        }

        @Override public void generateSurface(WorldInfo info, Random random, int chunkX, int chunkZ, ChunkData chunk) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int worldX = 16 * chunkX + x;
                    int worldZ = 16 * chunkZ + z;
                    for (Room room : rooms) {
                        if (room.contains(worldX, worldZ)) surface(chunk, room, x, z, worldX - room.centerX(), worldZ);
                    }
                }
            }
        }

        private void surface(ChunkData chunk, Room room, int x, int z, int dx, int dz) {
            double angle = Math.atan2(dz, dx) + Math.PI;
            int index = Math.min(zones.size() - 1, (int) (zones.size() * angle / (2 * Math.PI)));
            var zone = zones.get(index);
            chunk.setBlock(x, floor, z, zone.surface());
            chunk.setBlock(x, floor - 1, z, zone.cover());
            if (Math.abs(dx) <= deckRadius && Math.abs(dz) <= deckRadius) {
                chunk.setBlock(x, deck, z, Material.SMOOTH_QUARTZ);
            }
            if (room.sumo()) return;
            if (Math.abs(dx) == room.radius() || Math.abs(dz) == room.radius()) {
                chunk.setRegion(x, floor + 1, z, x + 1, floor + 4, z + 1, zone.cover());
            } else if (Math.abs(dx) >= 9 && Math.abs(dz) >= 9
                && Math.floorMod(dx + 1, 14) < 3 && Math.floorMod(dz + 1, 14) < 3) {
                chunk.setRegion(x, floor + 1, z, x + 1, floor + 3, z + 1, zone.cover());
            }
        }
    }
}

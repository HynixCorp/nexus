package us.jcedeno.nexus.skywars;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import org.bukkit.Material;
import us.jcedeno.nexus.game.world.IslandLayout.Island;
import us.jcedeno.nexus.game.world.IslandLayout.Tier;
import us.jcedeno.nexus.game.world.IslandLayout;

/** Materializes seeded island footprints into chunk-local block batches without accessing the world. */
final class ArenaPlan {
    private record Palette(Material surface, Material edge, Material core, Material fleck) {}

    private static final List<Palette> PALETTES = List.of(
        new Palette(Material.GRASS_BLOCK, Material.DIRT, Material.STONE, Material.ANDESITE),
        new Palette(Material.RED_SANDSTONE, Material.TERRACOTTA, Material.SANDSTONE, Material.ORANGE_TERRACOTTA),
        new Palette(Material.MOSS_BLOCK, Material.ROOTED_DIRT, Material.TUFF, Material.MOSSY_COBBLESTONE),
        new Palette(Material.SNOW_BLOCK, Material.PACKED_ICE, Material.DEEPSLATE, Material.CALCITE));

    record Position(int x, int y, int z) {
        ChunkPosition chunk() {
            return new ChunkPosition(x >> 4, z >> 4);
        }
    }

    record ChunkPosition(int x, int z) {}
    record Placement(Position position, Material material) {}
    record Batch(ChunkPosition chunk, List<Placement> blocks) {}

    final IslandLayout layout;
    final List<Batch> batches;
    final List<Position> cages;
    final List<List<Position>> cagesByIsland;
    final Map<Position, Tier> chests;

    ArenaPlan(long seed, SkyWarsSettings.Arena settings) {
        this(seed, settings, 0);
    }

    ArenaPlan(long seed, SkyWarsSettings.Arena settings, int cageRise) {
        layout = IslandLayout.generate(seed, settings.spawnCount(), settings.spawnRadius(), settings.centerRadius(),
            settings.sideCount(), settings.sideRadius(), settings.gap(), PALETTES.size());
        Map<ChunkPosition, List<Placement>> byChunk = new LinkedHashMap<>();
        var cageBlocks = new ArrayList<List<Position>>();
        var chestBlocks = new LinkedHashMap<Position, Tier>();
        int y = settings.height();
        for (Island island : layout.islands()) {
            terrain(island, y, byChunk);
            switch (island.tier()) {
                case SPAWN -> {
                    var blocks = new ArrayList<Position>();
                    cage(island, y + 3 + cageRise, byChunk, blocks);
                    cageBlocks.add(List.copyOf(blocks));
                    chest(island, -3, y, -2, byChunk, chestBlocks);
                    chest(island, 3, y, -2, byChunk, chestBlocks);
                    chest(island, 0, y, 3, byChunk, chestBlocks);
                }
                case SIDE -> chest(island, 0, y, 0, byChunk, chestBlocks);
                case CENTER -> {
                    chest(island, -4, y, -4, byChunk, chestBlocks);
                    chest(island, 4, y, -4, byChunk, chestBlocks);
                    chest(island, -4, y, 4, byChunk, chestBlocks);
                    chest(island, 4, y, 4, byChunk, chestBlocks);
                }
            }
        }
        batches = byChunk.entrySet().stream().map(entry ->
            new Batch(entry.getKey(), List.copyOf(entry.getValue()))).toList();
        cagesByIsland = List.copyOf(cageBlocks);
        cages = cagesByIsland.stream().flatMap(List::stream).toList();
        chests = Map.copyOf(chestBlocks);
    }

    private static void terrain(Island island, int y, Map<ChunkPosition, List<Placement>> chunks) {
        var random = new SplittableRandom(island.shapeSeed());
        var palette = PALETTES.get(island.palette());
        int radius = island.radius();
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                double distance = Math.hypot(x, z);
                double edge = radius - random.nextDouble(0.8);
                if (distance > edge) {
                    continue;
                }
                int depth = 2 + (int) ((radius - distance) / 2) + random.nextInt(2);
                for (int layer = 0; layer < depth; layer++) {
                    Material material = switch (layer) {
                        case 0 -> palette.surface();
                        case 1 -> palette.edge();
                        default -> random.nextInt(5) == 0 ? palette.fleck() : palette.core();
                    };
                    put(chunks, new Position(island.x() + x, y - layer, island.z() + z), material);
                }
            }
        }
    }

    private static void cage(Island island, int y, Map<ChunkPosition, List<Placement>> chunks,
                             List<Position> cageBlocks) {
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                for (int layer = 0; layer <= 4; layer++) {
                    if (layer == 0 || layer == 4 || Math.abs(x) == 2 || Math.abs(z) == 2) {
                        var position = new Position(island.x() + x, y + layer, island.z() + z);
                        cageBlocks.add(position);
                        put(chunks, position, Material.GLASS);
                    }
                }
            }
        }
    }

    private static void chest(Island island, int dx, int y, int dz, Map<ChunkPosition, List<Placement>> chunks,
                              Map<Position, Tier> chests) {
        var position = new Position(island.x() + dx, y + 1, island.z() + dz);
        chests.put(position, island.tier());
        put(chunks, position, Material.CHEST);
    }

    private static void put(Map<ChunkPosition, List<Placement>> chunks, Position position, Material material) {
        chunks.computeIfAbsent(position.chunk(), ignored -> new ArrayList<>()).add(new Placement(position, material));
    }
}

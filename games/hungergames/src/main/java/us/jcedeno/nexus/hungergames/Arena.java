package us.jcedeno.nexus.hungergames;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.bukkit.*;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.bukkit.plugin.Plugin;

/** Generates one circular island and warms intersecting chunks in bounded asynchronous batches. */
final class Arena extends ChunkGenerator {
    final ArenaPlan plan;
    private final int batch;
    private final Queue<ArenaPlan.Point> pending = new ArrayDeque<>();
    private final List<CompletableFuture<Chunk>> loading = new ArrayList<>();
    private final Set<ArenaPlan.Point> arrivalChunks = new HashSet<>();
    World world;

    Arena(Rules rules) {
        plan = new ArenaPlan(rules);
        batch = rules.batch();
        arrivalChunks.add(new ArenaPlan.Point(0, 0));
        for (var p : plan.seats) arrivalChunks.add(new ArenaPlan.Point(p.x() >> 4, p.z() >> 4));
        int n = Math.ceilDiv(plan.radius, 16);
        for (int x = -n; x <= n; x++) for (int z = -n; z <= n; z++) {
            if (Math.hypot(x * 16 + 8, z * 16 + 8) <= plan.radius + 12) pending.add(new ArenaPlan.Point(x, z));
        }
    }

    void open(long seed) {
        world = Objects.requireNonNull(new WorldCreator("hg-" + UUID.randomUUID()).seed(seed)
            .generator(this).generateStructures(false).createWorld());
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setDifficulty(Difficulty.NORMAL);
        world.setTime(1000);
        world.setSpawnLocation(0, ArenaPlan.FLOOR + 4, 0);
        world.getWorldBorder().setCenter(0.5, 0.5);
        world.getWorldBorder().setSize(plan.radius * 2.0);
    }

    Location gallery() {
        return new Location(world, 0.5, ArenaPlan.GALLERY + 1, 0.5);
    }

    boolean warm(Plugin owner) {
        loading.removeIf(future -> {
            if (!future.isDone()) return false;
            Chunk chunk = future.join(); // Already complete. Propagate generation failures.
            if (arrivalChunks.contains(new ArenaPlan.Point(chunk.getX(), chunk.getZ()))) chunk.addPluginChunkTicket(owner);
            return true;
        });
        while (loading.size() < batch && !pending.isEmpty()) {
            var chunk = pending.remove();
            loading.add(world.getChunkAtAsync(chunk.x(), chunk.z()));
        }
        return pending.isEmpty() && loading.isEmpty();
    }

    @Override public Location getFixedSpawnLocation(World world, Random random) {
        return new Location(world, 0.5, ArenaPlan.FLOOR + 4, 0.5);
    }

    @Override public void generateNoise(WorldInfo info, Random random, int cx, int cz, ChunkData data) {
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
            int gx = cx * 16 + x, gz = cz * 16 + z;
            if (gx * (long)gx + gz * (long)gz > plan.radius * plan.radius) continue;
            int height = plan.height(gx, gz);
            data.setRegion(x, ArenaPlan.FLOOR - 9, z, x + 1, height - 2, z + 1, Material.STONE);
            data.setRegion(x, height - 2, z, x + 1, height, z + 1, Material.DIRT);
            data.setBlock(x, height, z, Material.GRASS_BLOCK);
        }
        for (var write : plan.writes(cx, cz)) {
            var pos = write.block();
            data.setBlock(pos.x() & 15, pos.y(), pos.z() & 15, write.type());
        }
    }

    Location seat(int index) {
        var p = plan.seats.get(index);
        return new Location(world, p.x() + 0.5, ArenaPlan.FLOOR + 2, p.z() + 0.5,
            (float)Math.toDegrees(Math.atan2(p.x(), -p.z())), 0);
    }
}

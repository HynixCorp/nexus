package us.jcedeno.nexus.skywars;

import io.papermc.paper.math.Position;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Block;
import org.bukkit.block.Chest;
import org.bukkit.block.Vault;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.loot.LootTables;
import us.jcedeno.nexus.core.NexusApi;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.game.world.IslandLayout.Tier;
import us.jcedeno.nexus.game.world.VoidChunkGenerator;
import us.jcedeno.nexus.skywars.ArenaPlan.Batch;

/** One disposable void world. Chunk loading is asynchronous and block placement is budgeted per tick. */
final class SkyWarsArena {
    private static final int PARALLEL_CHUNK_LOADS = 4;
    private static final double[][] CAGE_OFFSETS = {{-0.65, -0.65}, {0.65, 0.65}, {-0.65, 0.65}, {0.65, -0.65}};

    private final JavaPlugin plugin;
    private final SkyWarsSettings settings;
    private final SkyWarsLoot loot;
    private final CompletableFuture<ArenaPlan> planning = new CompletableFuture<>();
    private ChunkLoadQueue<Batch> loading;
    private ChunkLoadQueue.Loaded<Batch> current;

    private ArenaPlan plan;
    private World world;
    private int cursor;
    private boolean ready;

    SkyWarsArena(JavaPlugin plugin, SkyWarsSettings settings, SkyWarsLoot loot) {
        this.plugin = plugin;
        this.settings = settings;
        this.loot = loot;
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                planning.complete(new ArenaPlan(settings.seed(), settings.arena(), settings.cageRise()));
            } catch (RuntimeException error) {
                planning.completeExceptionally(error);
            }
        });
    }

    void buildTick() {
        if (ready || !planning.isDone()) {
            return;
        }
        if (plan == null) {
            plan = planning.resultNow();
            world = createWorld();
            loading = new ChunkLoadQueue<>(world, plan.batches,
                batch -> new ChunkLoadQueue.Position(batch.chunk().x(), batch.chunk().z()), PARALLEL_CHUNK_LOADS);
        }
        for (int budget = settings.arena().blocksPerTick(); budget > 0;) {
            if (current == null) {
                loading.request();
                if (loading.exhausted()) {
                    ready = true;
                    plugin.getLogger().info("SkyWars arena ready with " + plan.layout.spawns().size()
                        + " spawn cages and " + plan.chests.size() + " loot chests");
                    return;
                }
                current = loading.pollReady();
                if (current == null) return;
                current.chunk().addPluginChunkTicket(plugin);
            }
            var blocks = current.job().blocks();
            int end = Math.min(blocks.size(), cursor + budget);
            budget -= end - cursor;
            while (cursor < end) {
                var placement = blocks.get(cursor++);
                var block = blockAt(placement.position());
                var tier = plan.chests.get(placement.position());
                if (settings.vaults() && tier == Tier.CENTER) {
                    block.setType(Material.VAULT, false);
                    configureVault(block);
                } else {
                    block.setType(placement.material(), false);
                    if (tier != null) fill(placement.position(), tier, 0);
                }
            }
            if (cursor == blocks.size()) {
                current = null;
                cursor = 0;
            }
        }
    }

    private World createWorld() {
        String name = "skywars-" + UUID.randomUUID();
        int y = settings.arena().height();
        var creator = WorldCreator.ofKey(new NamespacedKey(plugin, name))
            .seed(settings.seed())
            .generator(new VoidChunkGenerator())
            .generateStructures(false)
            .forcedSpawnPosition(Position.block(0, y + 1, 0), 0, 0);
        World arena = plugin.getServer().createWorld(creator);
        if (arena == null) {
            throw new IllegalStateException("Could not create SkyWars void world");
        }
        arena.setAutoSave(false);
        arena.setGameRule(GameRules.PVP, true);
        arena.setGameRule(GameRules.SPAWN_MOBS, false);
        arena.setGameRule(GameRules.ADVANCE_TIME, false);
        arena.setGameRule(GameRules.ADVANCE_WEATHER, false);
        arena.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        arena.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        arena.setGameRule(GameRules.RESPAWN_RADIUS, 0);
        arena.setGameRule(GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, false);
        arena.getWorldBorder().setCenter(0.5, 0.5);
        arena.getWorldBorder().setSize(plan.layout.borderSize());
        return arena;
    }

    boolean ready() {
        return ready;
    }

    boolean contains(World candidate) {
        return world != null && world.equals(candidate);
    }

    Location cageSpawn(int group, int slot) {
        var island = plan.layout.spawns().get(group);
        int y = settings.arena().height() + 4 + settings.cageRise();
        double[] offset = settings.mode().teamSize == 1 ? null : CAGE_OFFSETS[slot];
        double x = island.x() + 0.5 + (offset == null ? 0 : offset[0]);
        double z = island.z() + 0.5 + (offset == null ? 0 : offset[1]);
        float yaw = (float) Math.toDegrees(Math.atan2(x - 0.5, 0.5 - z));
        return new Location(world, x, y, z, yaw, 20);
    }

    Location overlook() {
        return new Location(world, 0.5, settings.arena().height() + 10, 0.5);
    }

    void styleCage(int group, Player player) {
        var glass = NexusApi.get().cosmetics().cageBlock(player);
        if (glass == null || (glass.getMaterial() != Material.GLASS
                && !glass.getMaterial().name().endsWith("_STAINED_GLASS"))) {
            glass = Material.GLASS.createBlockData();
        }
        for (var position : plan.cagesByIsland.get(group)) blockAt(position).setBlockData(glass, false);
    }

    private static void configureVault(Block block) {
        if (block.getState() instanceof Vault vault) {
            vault.setKeyItem(ItemStack.of(Material.TRIAL_KEY));
            vault.setLootTable(LootTables.TRIAL_CHAMBERS_REWARD.getLootTable());
            vault.update(false, false);
        }
    }

    void releaseCages() {
        for (var position : plan.cages) {
            blockAt(position).setType(Material.AIR, false);
        }
    }

    void refill(int generation) {
        plan.chests.forEach((position, tier) -> fill(position, tier, generation));
    }

    private void fill(ArenaPlan.Position position, Tier tier, int generation) {
        if (blockAt(position).getState(false) instanceof Chest chest) {
            long seed = settings.seed() ^ (341873128712L * position.x())
                ^ (132897987541L * position.z()) ^ (0x9E3779B97F4A7C15L * generation);
            loot.fill(tier, chest.getBlockInventory(), new SplittableRandom(seed));
        }
    }

    private Block blockAt(ArenaPlan.Position position) {
        return world.getBlockAt(position.x(), position.y(), position.z());
    }

    boolean isLootChest(Block block) {
        return contains(block.getWorld()) && plan.chests.containsKey(
            new ArenaPlan.Position(block.getX(), block.getY(), block.getZ()));
    }

    void shrinkBorder(int size, int duration) {
        var border = world.getWorldBorder();
        border.changeSize(Math.min(size, border.getSize()), duration * 20L);
    }

    void dispose(Location lobby) {
        if (world == null) {
            return;
        }
        for (var player : world.getPlayers()) {
            player.teleport(lobby);
        }
        world.removePluginChunkTickets(plugin);
        Path folder = world.getWorldPath().toAbsolutePath().normalize();
        Path level = plugin.getServer().getLevelDirectory().toAbsolutePath().normalize();
        boolean separateDirectory = !level.startsWith(folder) && plugin.getServer().getWorlds().stream()
            .filter(other -> !other.equals(world))
            .noneMatch(other -> other.getWorldPath().toAbsolutePath().normalize().startsWith(folder));
        if (plugin.getServer().unloadWorld(world, false) && separateDirectory) {
            Thread.ofVirtual().name("skywars-world-cleanup").start(() -> deleteWorld(folder));
        }
    }

    private void deleteWorld(Path folder) {
        try (var paths = Files.walk(folder)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException error) {
            plugin.getLogger().log(Level.WARNING, "Could not delete discarded SkyWars world " + folder, error);
        }
    }
}

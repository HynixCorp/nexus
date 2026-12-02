package us.jcedeno.nexus.bedwars;

import io.papermc.paper.math.Position;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Block;
import org.bukkit.block.Vault;
import org.bukkit.block.data.type.Bed;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.game.world.VoidChunkGenerator;

/** Builds and protects the disposable void world and tracks blocks placed during a match. */
final class BedWarsArena {
    private final Plugin plugin;
    private final BedWarsSettings settings;
    private final CompletableFuture<ArenaPlan> planning = new CompletableFuture<>();
    private final Set<ArenaPlan.Point> placed = new HashSet<>();
    private ChunkLoadQueue<ArenaPlan.Batch> queue;
    private ChunkLoadQueue.Loaded<ArenaPlan.Batch> current;
    private int cursor;
    private ArenaPlan plan;
    private World world;
    private boolean ready;

    BedWarsArena(Plugin plugin, BedWarsSettings settings) {
        this.plugin = plugin;
        this.settings = settings;
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                planning.complete(new ArenaPlan(settings));
            } catch (RuntimeException failure) {
                planning.completeExceptionally(failure);
            }
        });
    }

    void buildTick() {
        if (ready || !planning.isDone()) return;
        if (plan == null) {
            plan = planning.resultNow();
            createWorld();
            queue = new ChunkLoadQueue<>(world, plan.batches, ArenaPlan.Batch::chunk, 4);
        }
        for (int budget = settings.layout().blocksPerTick(); budget > 0;) {
            if (current == null) {
                queue.request();
                if (queue.exhausted()) {
                    for (var point : plan.vaults) configureVault(point);
                    ready = true;
                    plugin.getLogger().info("Bed Wars arena ready with " + plan.bases.size() + " team islands");
                    return;
                }
                current = queue.pollReady();
                if (current == null) return;
                current.chunk().addPluginChunkTicket(plugin);
            }
            var writes = current.job().writes();
            int end = Math.min(writes.size(), cursor + budget);
            budget -= end - cursor;
            while (cursor < end) {
                var write = writes.get(cursor++);
                block(write.point()).setType(write.material(), false);
            }
            if (end == writes.size()) {
                current = null;
                cursor = 0;
            }
        }
    }

    private void createWorld() {
        var key = new NamespacedKey(plugin, "bedwars-" + UUID.randomUUID());
        world = Bukkit.createWorld(WorldCreator.ofKey(key).generator(new VoidChunkGenerator()).generateStructures(false)
            .forcedSpawnPosition(Position.block(0, settings.layout().height() + 1, 0), 0, 0));
        if (world == null) throw new IllegalStateException("Could not create Bed Wars world");
        world.setAutoSave(false);
        world.setGameRule(GameRules.PVP, true);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        world.setGameRule(GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER, 0);
        world.setGameRule(GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, false);
        world.getWorldBorder().setCenter(0.5, 0.5);
        world.getWorldBorder().setSize(2.0 * (settings.layout().teamRadius() + settings.layout().baseSize() + settings.layout().borderPadding()));
    }

    private void configureVault(ArenaPlan.Point point) {
        var block = block(point);
        var data = (org.bukkit.block.data.type.Vault) block.getBlockData();
        data.setOminous(true);
        block.setBlockData(data, false);
        var vault = (Vault) block.getState();
        var loot = Bukkit.getLootTable(settings.mutator().vaults().loot());
        if (loot == null) throw new IllegalArgumentException("Unknown Bed Wars vault loot table");
        vault.setKeyItem(ItemStack.of(Material.OMINOUS_TRIAL_KEY));
        vault.setLootTable(loot);
        vault.setDisplayedLootTable(loot);
        vault.update(true, false);
    }

    World world() { return world; }
    boolean contains(World candidate) { return world != null && world.equals(candidate); }
    boolean ready() { return ready; }
    ArenaPlan plan() { return plan; }

    boolean isVault(Block block) {
        return ready && contains(block.getWorld()) && plan.vaults.contains(point(block));
    }

    Block block(ArenaPlan.Point point) { return world.getBlockAt(point.x(), point.y(), point.z()); }

    Location at(ArenaPlan.Point point) { return new Location(world, point.x() + 0.5, point.y(), point.z() + 0.5); }

    Location spawn(ArenaPlan.Base base) {
        var location = at(base.spawn());
        location.setDirection(base.inward().getDirection());
        return location;
    }

    Location overlook() { return new Location(world, 0.5, settings.layout().height() + settings.layout().spectatorHeight(), 0.5); }

    void bed(ArenaPlan.Base base, boolean present) {
        var foot = base.bed();
        if (settings.mode().eggWars()) {
            block(foot).setType(present ? Material.DRAGON_EGG : Material.AIR, false);
            return;
        }
        var head = foot.shift(base.inward(), 1);
        if (!present) {
            block(foot).setType(Material.AIR, false);
            block(head).setType(Material.AIR, false);
            return;
        }
        var data = (Bed) base.colour().block("BED").createBlockData();
        data.setFacing(base.inward());
        data.setPart(Bed.Part.FOOT);
        block(foot).setBlockData(data, false);
        data.setPart(Bed.Part.HEAD);
        block(head).setBlockData(data, false);
    }

    boolean spawnArea(ArenaPlan.Base base, Location location) {
        var layout = settings.layout();
        return near(base.spawn(), location, layout.spawnRadius()) || shopArea(base, location);
    }

    private boolean shopArea(ArenaPlan.Base base, Location location) {
        int radius = settings.layout().shopRadius();
        return near(base.shop(), location, radius) || near(base.upgrades(), location, radius);
    }

    static boolean near(ArenaPlan.Point point, Location location, int radius) {
        return point.near(location.getX(), location.getY(), location.getZ(), radius);
    }

    boolean canBuild(Block block) {
        if (!settings.layout().buildHeight(block.getY()) || !world.getWorldBorder().isInside(block.getLocation())) return false;
        Location location = block.getLocation().add(0.5, 0, 0.5);
        int radius = settings.layout().generatorRadius();
        for (var base : plan.bases) {
            if (spawnArea(base, location) || near(base.forge(), location, radius)) return false;
        }
        for (var point : plan.diamond) if (near(point, location, radius)) return false;
        for (var point : plan.emerald) if (near(point, location, radius)) return false;
        for (var point : plan.vaults) if (near(point, location, radius)) return false;
        return true;
    }

    boolean placed(Block block) { return placed.contains(point(block)); }
    void track(Block block) { placed.add(point(block)); }
    void forget(Block block) { placed.remove(point(block)); }

    static ArenaPlan.Point point(Block block) { return new ArenaPlan.Point(block.getX(), block.getY(), block.getZ()); }

    void retire(Location lobby) {
        if (world == null) return;
        world.removePluginChunkTickets(plugin);
        for (Player player : world.getPlayers()) player.teleport(lobby, TeleportCause.PLUGIN);
        Bukkit.unloadWorld(world, false);
    }
}

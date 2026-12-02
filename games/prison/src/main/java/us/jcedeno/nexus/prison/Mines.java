package us.jcedeno.nexus.prison;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Vault;
import org.bukkit.entity.Breeze;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/** On-demand, one-chunk shafts. One round-robin construction queue shares a single tick budget. */
final class Mines {
    static final int TRIAL = 26;
    private final PrisonPlugin plugin;
    final Rules rules;
    final World world;
    private final Map<Integer, Shaft> shafts = new HashMap<>();
    private final Map<UUID, Integer> requested = new HashMap<>();
    private final Map<UUID, Shaft> playing = new HashMap<>();
    private final ArrayDeque<Shaft> building = new ArrayDeque<>();
    long tick;

    Mines(PrisonPlugin plugin, Rules rules, World world) {
        this.plugin = plugin;
        this.rules = rules;
        this.world = world;
        if (rules.top() + 6 >= world.getMaxHeight() || rules.top() - rules.depth() < world.getMinHeight())
            throw new IllegalArgumentException("Mine exceeds world height");
    }

    final class Shaft {
        final int id, x, z, span = rules.width() + 2;
        final ResetCycle cycle;
        final Set<UUID> occupants = new HashSet<>();
        final Chunk chunk;
        long emptySince, nextBreeze;
        boolean awaitingEvacuation;
        Breeze breeze;

        Shaft(int id, Chunk chunk) {
            this.id = id;
            this.chunk = chunk;
            x = chunk.getX() * 16 + 1;
            z = chunk.getZ() * 16 + 1;
            cycle = new ResetCycle(span * span * (rules.depth() + 5), rules.width() * rules.width() * rules.depth(),
                rules.interval(), rules.depletion());
            emptySince = tick;
        }

        Location landing() { return new Location(world, x + .5, rules.top() + 1, z + 1.5, -90, 0); }

        boolean permits(Realm.Miner miner) {
            if (id == TRIAL) return miner.rank >= rules.trialRank();
            if (id > TRIAL) return id == TRIAL + miner.deed;
            return id <= miner.rank;
        }

        boolean overPit(int bx, int bz) {
            return bx > x && bx < x + span - 1 && bz > z && bz < z + span - 1;
        }

        boolean inside(Block b) {
            return b.getWorld() == world && overPit(b.getX(), b.getZ()) && b.getY() <= rules.top() && b.getY() > rules.top() - rules.depth();
        }

        boolean onDeck(Location loc) {
            return loc.getWorld() == world && loc.getBlockX() >= x && loc.getBlockX() < x + span
                && loc.getBlockZ() >= z && loc.getBlockZ() < z + span && loc.getY() >= rules.top() - rules.depth();
        }

        int tier() { return id == TRIAL ? rules.trialRank() : id > TRIAL ? 0 : id; }

        void write(int season) {
            int index = cycle.cursor();
            int dx = index % span, dz = index / span % span, dy = index / (span * span);
            Material material = Material.DEEPSLATE_BRICKS;
            if (dy > rules.depth()) {
                // The trial vault retains its rewarded-player data across refills and restarts.
                if (id == TRIAL && dx == span - 1 && dz == 0 && dy == rules.depth() + 1) {
                    cycle.wrote(tick);
                    return;
                }
                material = Material.AIR;
            } else if (dy > 0 && dx > 0 && dz > 0 && dx < span - 1 && dz < span - 1) {
                var rng = ThreadLocalRandom.current();
                var row = id == TRIAL ? rules.trialPalette() : rules.ranks().get(id > TRIAL ? 0 : id);
                if (rng.nextInt(100) < rules.seasonal()) row = rules.seasons().get(season);
                material = row.get(rng.nextInt(row.size()));
            }
            var block = world.getBlockAt(x + dx, rules.top() - rules.depth() + dy, z + dz);
            if (block.getType() != material) block.setType(material, false);
            cycle.wrote(tick);
        }
    }

    void visit(Player p, int id) {
        requested.put(p.getUniqueId(), id);
        var found = shafts.get(id);
        if (found != null && !found.cycle.locked()) { enter(p, found); return; }
        plugin.tell(p, "preparing");
        if (shafts.containsKey(id)) return;
        shafts.put(id, null);
        // Private deeds use a grid to keep coordinates within the world border.
        world.getChunkAtAsync(id % 1024 * 3, id / 1024 * 3).whenComplete((chunk, error) -> {
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (error != null) {
                    shafts.remove(id);
                    plugin.getLogger().warning("Unable to prepare mine " + id + ": " + error);
                    requested.entrySet().removeIf(e -> {
                        if (e.getValue() != id) return false;
                        var player = Bukkit.getPlayer(e.getKey());
                        if (player != null) plugin.tell(player, "load-failed");
                        return true;
                    });
                    return;
                }
                chunk.addPluginChunkTicket(plugin);
                var shaft = new Shaft(id, chunk);
                // Rejoining miners may still be standing inside the previous incarnation of the pit.
                var landing = shaft.landing();
                landing.clone().subtract(0, 1, 0).getBlock().setType(Material.DEEPSLATE_BRICKS, false);
                landing.getBlock().setType(Material.AIR, false);
                landing.clone().add(0, 1, 0).getBlock().setType(Material.AIR, false);
                shafts.put(id, shaft);
                queueWhenSafe(shaft, false);
            });
        });
    }

    void leave(UUID id) {
        requested.remove(id);
        var old = playing.remove(id);
        if (old != null) {
            old.occupants.remove(id);
            if (old.occupants.isEmpty()) old.emptySince = tick;
        }
    }

    Shaft current(UUID id) { return playing.get(id); }

    private void enter(Player p, Shaft s) {
        if (!p.teleport(s.landing())) return;
        leave(p.getUniqueId());
        playing.put(p.getUniqueId(), s);
        s.occupants.add(p.getUniqueId());
        plugin.tell(p, "arrived", "mine", s.id == TRIAL ? "Trial" : s.id > TRIAL ? "Private" : Rules.letter(s.id));
    }

    private void queueWhenSafe(Shaft shaft, boolean notify) {
        shaft.awaitingEvacuation = false;
        for (Player player : world.getPlayers()) {
            var location = player.getLocation();
            if (!shaft.onDeck(location) || !shaft.overPit(location.getBlockX(), location.getBlockZ())) continue;
            player.teleport(shaft.landing());
            var after = player.getLocation();
            // Another listener may cancel or redirect the evacuation. Keep the shaft locked until it is clear.
            if (shaft.onDeck(after) && shaft.overPit(after.getBlockX(), after.getBlockZ()))
                shaft.awaitingEvacuation = true;
        }
        if (notify) for (UUID id : shaft.occupants) {
            var p = Bukkit.getPlayer(id);
            if (p != null) plugin.tell(p, "reset");
        }
        if (!shaft.awaitingEvacuation) building.add(shaft);
    }

    void advance() {
        tick++;
        var iterator = shafts.values().iterator();
        while (iterator.hasNext()) {
            var s = iterator.next();
            if (s == null) continue;
            if (s.awaitingEvacuation && tick % 20 == 0) queueWhenSafe(s, false);
            if (s.cycle.locked()) continue;
            if (s.occupants.isEmpty()) {
                if (tick - s.emptySince > rules.interval()) {
                    world.removePluginChunkTicket(s.chunk.getX(), s.chunk.getZ(), plugin);
                    if (s.breeze != null) s.breeze.remove();
                    iterator.remove();
                }
                continue;
            }
            if (s.cycle.beginIfDue(tick)) {
                queueWhenSafe(s, true);
            } else if (s.id == TRIAL && s.breeze != null && s.breeze.isValid() && tick % 20 == 0 &&
                (!s.onDeck(s.breeze.getLocation()) || s.breeze.getY() > rules.top() + 6)) {
                s.breeze.teleport(s.landing().add(s.span / 2, 1, s.span / 2));
            } else if (s.id == TRIAL && tick >= s.nextBreeze && (s.breeze == null || !s.breeze.isValid())) {
                var at = s.landing().add(s.span / 2, 1, s.span / 2);
                s.breeze = world.spawn(at, Breeze.class, mob -> mob.setPersistent(false));
                s.nextBreeze = tick + rules.breezeTicks();
            }
        }
        if (building.isEmpty()) return;
        int season = Math.floorMod(LocalDate.now(ZoneOffset.UTC).toEpochDay() / rules.seasonDays(), rules.seasons().size());
        long deadline = System.nanoTime() + rules.micros() * 1000L;
        for (int left = rules.batch(); left > 0 && !building.isEmpty() && System.nanoTime() < deadline; left--) {
            var s = building.remove();
            s.write(season);
            if (s.cycle.locked()) building.add(s);
            else {
                if (s.id == TRIAL) vault(s);
                var waiting = requested.entrySet().stream().filter(e -> e.getValue() == s.id)
                    .map(Map.Entry::getKey).toList();
                for (var id : waiting) {
                    var p = Bukkit.getPlayer(id);
                    if (p != null) enter(p, s);
                }
            }
        }
    }

    boolean isGuardian(Breeze mob) {
        var s = shafts.get(TRIAL);
        return s != null && mob.equals(s.breeze);
    }

    private void vault(Shaft s) {
        var block = world.getBlockAt(s.x + s.span - 1, rules.top() + 1, s.z);
        if (block.getType() == Material.VAULT) return;
        block.setType(Material.VAULT, false);
        var data = (org.bukkit.block.data.type.Vault)block.getBlockData();
        data.setOminous(true);
        block.setBlockData(data, false);
        var state = (Vault)block.getState();
        var loot = Bukkit.getLootTable(NamespacedKey.fromString(rules.vaultLoot()));
        if (loot == null) throw new IllegalArgumentException("Unknown Prison vault loot table");
        state.setKeyItem(ItemStack.of(Material.OMINOUS_TRIAL_KEY));
        state.setLootTable(loot);
        state.setDisplayedLootTable(loot);
        state.update(true, false);
    }

    void close() {
        for (var s : shafts.values()) if (s != null) {
            if (s.breeze != null) s.breeze.remove();
            world.removePluginChunkTicket(s.chunk.getX(), s.chunk.getZ(), plugin);
        }
    }
}

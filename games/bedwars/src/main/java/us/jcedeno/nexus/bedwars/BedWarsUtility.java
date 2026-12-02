package us.jcedeno.nexus.bedwars;

import static us.jcedeno.nexus.bedwars.ShopCatalog.Kind;

import java.util.HashMap;
import java.util.Map;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.Egg;
import org.bukkit.entity.Fireball;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.WindCharge;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import org.bukkit.util.BoundingBox;

/** Shop utilities and the team crafter's production. */
final class BedWarsUtility {
    private record Bridge(Player owner, long expires, Material blocks, Location previous) {}

    private final BedWarsMatch match;
    private final Map<Egg, Bridge> eggs = new HashMap<>();

    BedWarsUtility(BedWarsMatch match) { this.match = match; }

    boolean use(Player player, EquipmentSlot hand, ItemStack item) {
        if (match.gear.is(item, Kind.FIREBALL)) {
            var direction = player.getEyeLocation().getDirection();
            var velocity = direction.clone().multiply(match.settings.utility().fireballSpeed());
            player.launchProjectile(Fireball.class, velocity, fireball -> {
                fireball.setDirection(velocity);
                fireball.setYield(match.settings.utility().fireballYield());
                fireball.setIsIncendiary(false);
            });
        } else if (match.gear.is(item, Kind.BRIDGE_EGG)) {
            var egg = player.launchProjectile(Egg.class);
            var team = match.team(player);
            eggs.put(egg, new Bridge(player, match.time() + match.settings.utility().eggTicks(),
                team.base.colour().block("WOOL"), egg.getLocation()));
        } else if (match.gear.is(item, Kind.BREEZE_ROD)) {
            player.launchProjectile(WindCharge.class);
        } else {
            return false;
        }
        consume(player, hand);
        return true;
    }

    void ignite(Player player, Block block, EquipmentSlot hand) {
        var tnt = block.getWorld().spawn(block.getLocation().add(0.5, 0, 0.5), TNTPrimed.class, primed -> {
            primed.setSource(player);
            primed.setIsIncendiary(false);
            primed.setFuseTicks(match.settings.utility().tntFuse());
            primed.setYield(match.settings.utility().tntYield());
        });
        tnt.setVelocity(new Vector(0, 0.06, 0));
        consume(player, hand);
    }

    boolean tower(Player player, Block origin, EquipmentSlot hand) {
        Material wool = match.team(player).base.colour().block("WOOL");
        var settings = match.settings.utility();
        int radius = settings.towerRadius();
        boolean placed = false;
        for (int height = 0; height < settings.towerHeight(); height++) {
            for (int x = -radius; x <= radius; x++) {
                for (int z = -radius; z <= radius; z++) {
                    if (height == settings.towerHeight() - 1 || Math.abs(x) == radius || Math.abs(z) == radius) {
                        if (x == 0 && z == -radius && height < 2) continue;
                        if (height == settings.towerHeight() - 1 && x == 0 && z == radius - 1) continue;
                        placed |= build(origin.getLocation().add(x, height, z), wool);
                    }
                }
            }
        }
        if (!placed) return false;
        for (int height = 0; height < settings.towerHeight(); height++) {
            var inside = origin.getLocation().add(0, height, radius - 1);
            if (inside.getBlock().getRelative(BlockFace.SOUTH).getType() == wool && build(inside, Material.LADDER)) {
                var block = inside.getBlock();
                var data = (Directional) block.getBlockData();
                data.setFacing(BlockFace.NORTH);
                block.setBlockData(data, false);
            }
        }
        consume(player, hand);
        return placed;
    }

    void tick(long ticks) {
        var iterator = eggs.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            var egg = entry.getKey();
            var bridge = entry.getValue();
            if (!egg.isValid() || ticks > bridge.expires() || !match.fighter(bridge.owner())) {
                egg.remove();
                iterator.remove();
                continue;
            }
            var current = egg.getLocation();
            var movement = current.toVector().subtract(bridge.previous().toVector());
            int steps = Math.clamp((int) Math.ceil(movement.length() * 2), 1, 8);
            boolean eastWest = Math.abs(movement.getX()) >= Math.abs(movement.getZ());
            for (int step = 1; step <= steps; step++) {
                var point = bridge.previous().clone().add(movement.clone().multiply((double) step / steps)).subtract(0, 2, 0);
                build(point, bridge.blocks());
                build(point.add(eastWest ? 0 : 1, 0, eastWest ? 1 : 0), bridge.blocks());
            }
            entry.setValue(new Bridge(bridge.owner(), bridge.expires(), bridge.blocks(), current));
        }
        var forge = match.settings.mutator().forge();
        if (forge != null && ticks % (forge.seconds() * 20L) == 0) {
            for (var team : match.teams()) craft(team, forge);
        }
    }

    private boolean build(Location location, Material material) {
        var world = location.getWorld();
        if (!world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) return false;
        var block = location.getBlock();
        if (!block.getType().isAir() || !match.arena.canBuild(block)) return false;
        var bounds = BoundingBox.of(block);
        if (world.getPlayers().stream().anyMatch(player -> match.fighter(player) && bounds.overlaps(player.getBoundingBox()))) return false;
        block.setType(material, false);
        match.arena.track(block);
        return true;
    }

    private void craft(BedWarsTeam team, BedWarsSettings.Forge forge) {
        if (!team.roster.alive() || !(match.arena.block(team.base.crafter()).getState() instanceof org.bukkit.block.Crafter device)) return;
        // Commit the recipe output and animation together. Updating a tile snapshot also writes its inventory.
        var inventory = device.getSnapshotInventory();
        inventory.setContents(device.getInventory().getContents());
        if (ShopTransaction.purchase(inventory, forge.material(), forge.ingredients(), ItemStack.of(forge.result()), null)
            != ShopTransaction.Result.OK) return;
        device.setCraftingTicks(6);
        device.update(false, false);
    }

    void close() {
        eggs.keySet().forEach(Egg::remove);
        eggs.clear();
    }

    private static void consume(Player player, EquipmentSlot hand) {
        var inventory = player.getInventory();
        var held = inventory.getItem(hand);
        if (held.getAmount() <= 1) inventory.setItem(hand, null);
        else inventory.setItem(hand, held.asQuantity(held.getAmount() - 1));
    }
}

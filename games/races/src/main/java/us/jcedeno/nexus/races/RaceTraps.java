package us.jcedeno.nexus.races;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.AbstractArrow.PickupStatus;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import us.jcedeno.nexus.races.RaceCourse.Tile;
import us.jcedeno.nexus.races.RaceCourse.Trap;
import us.jcedeno.nexus.races.RaceCourse.TrapKind;

final class RaceTraps {
    private record Activation(UUID owner, long ends, long rearm) {}

    private final World world;
    private final RaceSettings.Deathrun settings;
    private final Map<Tile, Trap> controls = new HashMap<>();
    private final Map<Trap, Activation> activations = new HashMap<>();
    private final Map<Arrow, UUID> arrows = new HashMap<>();

    RaceTraps(World world, List<Trap> traps, RaceSettings.Deathrun settings) {
        this.world = world;
        this.settings = settings;
        traps.forEach(trap -> controls.put(trap.control(), trap));
    }

    static Material floor(TrapKind kind) {
        return switch (kind) {
            case PISTON -> Material.WAXED_CUT_COPPER;
            case LAVA -> Material.MAGMA_BLOCK;
            case ARROWS -> Material.CHISELED_TUFF;
            case GUST -> Material.LIGHT_BLUE_CONCRETE;
        };
    }

    boolean activate(Tile control, UUID trapper, long tick, RaceRound round, List<Player> runners) {
        Trap trap = controls.get(control);
        if (trap == null || !round.canActivate(trapper, tick)) return false;
        Activation previous = activations.get(trap);
        if (previous != null && tick < previous.rearm()) return false;
        activations.put(trap, new Activation(trapper, tick + settings.active(), tick + settings.cooldown()));
        Location center = new Location(world, 0.5, 81, trap.z() + 0.5);
        world.playSound(center, Sound.BLOCK_DISPENSER_DISPENSE, 1, 0.8f);
        switch (trap.kind()) {
            case PISTON -> {
                surface(trap, Material.AIR);
                world.getBlockAt(-4, 80, trap.z()).setType(Material.REDSTONE_BLOCK);
            }
            case LAVA -> surface(trap, Material.LAVA);
            case ARROWS -> {
                for (int z = trap.z() - 1; z <= trap.z() + 1; z++) {
                    var arrow = world.spawnArrow(new Location(world, -2.6, 81.6, z + 0.5),
                        new Vector(1, 0, 0), (float) settings.arrowSpeed(), 0);
                    arrow.setGravity(false);
                    arrow.setPickupStatus(PickupStatus.DISALLOWED);
                    arrows.put(arrow, trapper);
                }
            }
            case GUST -> {
                world.spawnParticle(Particle.GUST_EMITTER_SMALL, center, 3, 1, 0.3, 1, 0);
                for (Player player : runners) {
                    if (within(player.getLocation(), trap)) player.setVelocity(new Vector(-settings.gustSpeed(), 0.4, 0));
                }
            }
        }
        return true;
    }

    UUID lavaOwner(Location at, long tick) {
        for (var active : activations.entrySet()) {
            if (active.getKey().kind() == TrapKind.LAVA && tick < active.getValue().ends()
                && at.getY() < 81.01 && within(at, active.getKey())) return active.getValue().owner();
        }
        return null;
    }

    UUID fallOwner(Location at, long tick) {
        for (var active : activations.entrySet()) {
            Trap trap = active.getKey();
            if ((trap.kind() == TrapKind.GUST || trap.kind() == TrapKind.PISTON)
                && tick < active.getValue().ends() && Math.abs(at.getBlockZ() - trap.z()) <= 2) {
                return active.getValue().owner();
            }
        }
        return null;
    }

    UUID arrowHit(Arrow arrow) {
        UUID owner = arrows.remove(arrow);
        if (owner != null) arrow.remove();
        return owner;
    }

    void tick(long tick) {
        activations.forEach((trap, firing) -> {
            if (tick == firing.ends()) restore(trap);
        });
        activations.values().removeIf(firing -> tick >= firing.rearm());
        arrows.keySet().removeIf(arrow -> {
            if (!arrow.isValid()) return true;
            if (arrow.getTicksLived() < settings.active()) return false;
            arrow.remove();
            return true;
        });
    }

    void reset() {
        activations.keySet().forEach(this::restore);
        activations.clear();
        arrows.keySet().forEach(Arrow::remove);
        arrows.clear();
    }

    private boolean within(Location at, Trap trap) {
        return world.equals(at.getWorld()) && at.getBlockX() >= -2 && at.getBlockX() <= 2
            && Math.abs(at.getBlockZ() - trap.z()) <= 1 && at.getY() >= 80 && at.getY() < 84;
    }

    private void restore(Trap trap) {
        if (trap.kind() == TrapKind.PISTON) world.getBlockAt(-4, 80, trap.z()).setType(Material.AIR);
        if (trap.kind() == TrapKind.PISTON || trap.kind() == TrapKind.LAVA) surface(trap, floor(trap.kind()));
    }

    private void surface(Trap trap, Material material) {
        int firstX = trap.kind() == TrapKind.PISTON && material == Material.AIR ? -1 : -2;
        for (int x = firstX; x <= 2; x++) {
            for (int z = trap.z() - 1; z <= trap.z() + 1; z++) {
                world.getBlockAt(x, 80, z).setType(material, false);
            }
        }
    }
}

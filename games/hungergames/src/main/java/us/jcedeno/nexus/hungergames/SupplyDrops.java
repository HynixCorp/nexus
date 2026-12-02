package us.jcedeno.nexus.hungergames;

import static us.jcedeno.nexus.hungergames.Match.tag;

import java.util.HashSet;
import java.util.Set;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/** Animates one supply crate at a time and exposes landed crates to the match loot handler. */
final class SupplyDrops implements AutoCloseable {
    private static final int STEP_TICKS = 5;
    private static final double STEP_HEIGHT = 0.5;

    private final Match match;
    private final Set<ArenaPlan.Block> landed = new HashSet<>();
    private int nextSite;
    private Flight flight;

    private record Flight(ArenaPlan.Block site, BlockDisplay crate, BlockDisplay canopy) {
        void remove() {
            crate.remove();
            canopy.remove();
        }
    }

    SupplyDrops(Match match) { this.match = match; }

    boolean landed(ArenaPlan.Block block) { return landed.contains(block); }

    void tick(long ticks) {
        var settings = match.rules.modern();
        if (settings == null || ticks % STEP_TICKS != 0) return;
        if (flight != null) descend();
        long interval = 20L * settings.dropInterval();
        if (flight == null && nextSite < match.arena.plan.supplySites.size() && ticks >= interval * (nextSite + 1)) {
            var point = match.arena.plan.supplySites.get(nextSite++);
            start(point, settings.dropHeight());
        }
    }

    private void start(ArenaPlan.Point point, int height) {
        var site = new ArenaPlan.Block(point.x(), ArenaPlan.FLOOR + 1, point.z());
        var location = new Location(match.arena.world, site.x(), site.y() + height, site.z());
        var crate = display(location, Material.BARREL, new Vector3f(), new Vector3f(1));
        var canopy = display(location.clone().add(0, 2, 0), Material.RED_WOOL,
            new Vector3f(-1, 0, -1), new Vector3f(3, 0.25f, 3));
        flight = new Flight(site, crate, canopy);
        match.announce("supply-drop", tag("x", site.x()), tag("z", site.z()));
    }

    private static BlockDisplay display(Location at, Material material, Vector3f offset, Vector3f scale) {
        return at.getWorld().spawn(at, BlockDisplay.class, display -> {
            display.setPersistent(false);
            display.setBlock(material.createBlockData());
            display.setTeleportDuration(STEP_TICKS);
            display.setTransformation(new Transformation(offset, new Quaternionf(), scale, new Quaternionf()));
        });
    }

    private void descend() {
        var site = flight.site();
        var location = flight.crate().getLocation().subtract(0, STEP_HEIGHT, 0);
        if (location.getY() > site.y()) {
            flight.crate().teleport(location);
            flight.canopy().teleport(location.clone().add(0, 2, 0));
            return;
        }
        var block = match.arena.world.getBlockAt(site.x(), site.y(), site.z());
        if (block.isEmpty()) {
            block.setType(Material.CHEST);
            landed.add(site);
        }
        close();
    }

    @Override public void close() {
        if (flight == null) return;
        flight.remove();
        flight = null;
    }
}

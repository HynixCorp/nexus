package us.jcedeno.nexus.game.world;

import java.util.Objects;
import org.bukkit.Location;
import org.bukkit.World;

/** Inclusive block bounds in one world. */
public record Cuboid(World world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
    public Cuboid {
        Objects.requireNonNull(world);
        if (minX > maxX || minY > maxY || minZ > maxZ) throw new IllegalArgumentException("inverted cuboid");
    }
    public boolean contains(Location point) {
        return world.equals(point.getWorld()) && point.getBlockX() >= minX && point.getBlockX() <= maxX
            && point.getBlockY() >= minY && point.getBlockY() <= maxY && point.getBlockZ() >= minZ && point.getBlockZ() <= maxZ;
    }
}

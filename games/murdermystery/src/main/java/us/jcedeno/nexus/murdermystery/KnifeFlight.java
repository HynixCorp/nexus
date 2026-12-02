package us.jcedeno.nexus.murdermystery;

import java.util.function.Predicate;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

/** Sweeps each segment against block collision shapes and living players in travel order. */
final class KnifeFlight {
    record Step(Location end, Player victim, boolean finished) {}

    private final Vector direction;
    private final double speed;
    private double remaining;
    private Location position;

    KnifeFlight(Location start, double speed, double range) {
        position = start.clone();
        direction = start.getDirection().normalize();
        this.speed = speed;
        remaining = range;
    }

    Step advance(Predicate<Entity> target) {
        double distance = Math.min(remaining, speed);
        var world = position.getWorld();
        RayTraceResult wall = world.rayTraceBlocks(position, direction, distance, FluidCollisionMode.NEVER, true);
        var origin = position.toVector();
        double clearDistance = wall == null ? distance : wall.getHitPosition().distance(origin);
        RayTraceResult impact = clearDistance > 0 ? world.rayTraceEntities(position, direction, clearDistance, target) : null;
        if (impact != null && impact.getHitEntity() instanceof Player victim
            && (wall == null || impact.getHitPosition().distanceSquared(origin) < clearDistance * clearDistance)) {
            return new Step(position.clone().add(impact.getHitPosition().subtract(origin)), victim, true);
        }
        position = position.clone().add(direction.clone().multiply(clearDistance));
        remaining -= distance;
        return new Step(position.clone(), null, wall != null || remaining <= 0);
    }
}

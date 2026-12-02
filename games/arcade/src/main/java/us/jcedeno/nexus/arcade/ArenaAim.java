package us.jcedeno.nexus.arcade;

import java.util.Collection;
import java.util.Comparator;
import java.util.Optional;
import java.util.function.Predicate;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

/** Respects the nearest solid block for both ordinary hits and displays with custom hitboxes. */
final class ArenaAim {
    record Target<T>(T value, BoundingBox bounds) {}
    private record Hit<T>(T value, double distanceSquared) {}

    private ArenaAim() {}

    static RayTraceResult trace(Location eye, double range, Predicate<Entity> targets) {
        return eye.getWorld().rayTrace(eye, eye.getDirection(), range, FluidCollisionMode.NEVER, true, 0.0, targets);
    }

    static <T> Optional<T> display(Location eye, double range, Collection<Target<T>> targets) {
        Vector direction = eye.getDirection();
        var block = eye.getWorld().rayTraceBlocks(eye, direction, range, FluidCollisionMode.NEVER, true);
        return nearest(eye.toVector(), direction, range, block, targets);
    }

    static <T> Optional<T> nearest(Vector origin, Vector direction, double range, RayTraceResult block,
                                  Collection<Target<T>> targets) {
        double limit = block == null ? range * range : block.getHitPosition().distanceSquared(origin);
        return targets.stream().map(target -> {
            var hit = target.bounds().rayTrace(origin, direction, range);
            return new Hit<>(target.value(),
                hit == null ? Double.POSITIVE_INFINITY : hit.getHitPosition().distanceSquared(origin));
        }).filter(hit -> hit.distanceSquared() < limit).min(Comparator.comparingDouble(Hit::distanceSquared))
            .map(Hit::value);
    }
}

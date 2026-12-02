package us.jcedeno.nexus.defusal;

import java.util.UUID;
import java.util.random.RandomGenerator;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

final class ShotTrace {
    record Target(UUID player, BoundingBox body, double headFloor) {}
    record Hit(UUID player, boolean headshot) {}

    private ShotTrace() {}

    static Vector direction(Vector aim, double spread, double recoil, RandomGenerator random) {
        Vector forward = aim.clone().normalize();
        Vector right = forward.clone().crossProduct(new Vector(0, 1, 0));
        if (right.lengthSquared() < 1e-8) right = new Vector(1, 0, 0);
        right.normalize();
        Vector up = right.clone().crossProduct(forward).normalize();
        double angle = random.nextDouble() * Math.TAU;
        double radius = spread * Math.sqrt(random.nextDouble());
        return forward.add(right.multiply(radius * Math.cos(angle)))
            .add(up.multiply(radius * Math.sin(angle) + recoil)).normalize();
    }

    static Hit first(Vector origin, Vector direction, double distance, Iterable<Target> targets) {
        Hit hit = null;
        double nearest = distance * distance;
        for (var target : targets) {
            var collision = target.body().rayTrace(origin, direction, distance);
            if (collision == null) continue;
            var point = collision.getHitPosition();
            double squared = point.distanceSquared(origin);
            if (squared >= nearest) continue;
            nearest = squared;
            hit = new Hit(target.player(), point.getY() >= target.headFloor());
        }
        return hit;
    }
}

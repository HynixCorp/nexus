package us.jcedeno.nexus.tntgames;

import java.util.List;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.entity.Breeze;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

/** A visible arena hazard with supervised movement and damage-free gusts. */
final class BreezeHazard {
    private final FloorArena arena;
    private final TntSettings.Breeze rules;
    private Breeze breeze;
    private double phase;
    private long nextGust;
    private int floor;

    BreezeHazard(FloorArena arena, TntSettings.Breeze rules) {
        this.arena = arena;
        this.rules = rules;
    }

    void tick(long tick, List<Player> players) {
        if (rules.startTicks() == 0 || tick < rules.startTicks() || players.isEmpty()) return;
        if (breeze == null || !breeze.isValid()) {
            floor = arena.nearestLayer(players.getFirst().getY());
            breeze = arena.world().spawn(position(), Breeze.class, entity -> {
                entity.setAI(false);
                entity.setGravity(false);
                entity.setInvulnerable(true);
                entity.setCollidable(false);
                entity.setPersistent(false);
            });
            nextGust = tick + rules.gustTicks();
        }
        phase += rules.speed() / orbitRadius();
        breeze.teleport(position());
        if (tick < nextGust) return;
        nextGust = tick + rules.gustTicks();
        Location origin = breeze.getLocation();
        origin.getWorld().spawnParticle(Particle.GUST_EMITTER_SMALL, origin, 1);
        origin.getWorld().playSound(origin, Sound.ENTITY_BREEZE_SHOOT, 0.8f, 1);
        for (Player player : players) {
            if (player.getLocation().distanceSquared(origin) <= rules.radius() * rules.radius()) {
                push(player, origin, rules.push(), 0.28);
            }
        }
        floor = arena.nearestLayer(players.get((int) (tick / rules.gustTicks() % players.size())).getY());
    }

    private double orbitRadius() {
        return arena.radius() * 0.62;
    }

    private Location position() {
        double radius = orbitRadius();
        float yaw = (float) Math.toDegrees(phase);
        return new Location(arena.world(), 0.5 + Math.cos(phase) * radius, floor + 2,
            0.5 + Math.sin(phase) * radius, yaw, 0);
    }

    static void push(Player player, Location source, double strength, double lift) {
        Vector direction = player.getLocation().toVector().subtract(source.toVector()).setY(0);
        if (direction.lengthSquared() > 0.001) direction.normalize().multiply(strength);
        player.setVelocity(direction.setY(lift));
    }

    void close() {
        if (breeze != null) breeze.remove();
    }
}

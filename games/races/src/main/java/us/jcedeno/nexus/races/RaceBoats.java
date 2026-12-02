package us.jcedeno.nexus.races;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Player;
import org.bukkit.entity.boat.OakBoat;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;

final class RaceBoats {
    enum Item {
        BOOST(Material.BLAZE_POWDER), GUST(Material.BREEZE_ROD), SLOW(Material.SLIME_BALL);

        final Material material;
        Item(Material material) { this.material = material; }
        String key() { return name().toLowerCase(java.util.Locale.ROOT); }
    }

    private static final class Ride {
        final Boat boat;
        Item item;
        long nextPickup;
        boolean inBox;

        Ride(Boat boat) { this.boat = boat; }
    }

    private record SlowTrap(UUID owner, Location position, long expires) {}

    private final World world;
    private final RaceSettings.Boat settings;
    private final RaceCourse course;
    private final Map<UUID, Ride> rides = new LinkedHashMap<>();
    private final Map<Boat, UUID> drivers = new HashMap<>();
    private final List<SlowTrap> traps = new ArrayList<>();

    RaceBoats(World world, RaceSettings.Boat settings, RaceCourse course) {
        this.world = world;
        this.settings = settings;
        this.course = course;
    }

    void mount(Player player, Location at) {
        Ride ride = rides.get(player.getUniqueId());
        Item held = ride == null ? null : ride.item;
        long nextPickup = ride == null ? 0 : ride.nextPickup;
        remove(player.getUniqueId());
        Boat boat = world.spawn(at, OakBoat.class, entity -> {
            entity.setPersistent(false);
            entity.setInvulnerable(true);
        });
        var replacement = new Ride(boat);
        replacement.item = held;
        replacement.nextPickup = nextPickup;
        rides.put(player.getUniqueId(), replacement);
        drivers.put(boat, player.getUniqueId());
        boat.addPassenger(player);
    }

    UUID driver(Boat boat) { return drivers.get(boat); }

    Boat boat(UUID player) {
        Ride ride = rides.get(player);
        return ride == null ? null : ride.boat;
    }

    Item pickup(UUID player, Location at, long tick) {
        Ride ride = rides.get(player);
        boolean previous = ride.inBox;
        ride.inBox = course.itemBoxes.stream().anyMatch(box -> box.crosses(at));
        if (previous || !ride.inBox || tick < ride.nextPickup || ride.item != null) return null;
        int roll = ThreadLocalRandom.current().nextInt(settings.boostWeight() + settings.gustWeight() + settings.slowWeight());
        ride.item = roll < settings.boostWeight() ? Item.BOOST
            : roll < settings.boostWeight() + settings.gustWeight() ? Item.GUST : Item.SLOW;
        ride.nextPickup = tick + settings.cooldown();
        return ride.item;
    }

    void give(Player player, Item item, net.kyori.adventure.text.Component label) {
        var stack = new ItemStack(item.material);
        stack.editMeta(meta -> meta.displayName(label));
        player.getInventory().setItem(0, stack);
    }

    Item use(Player player, long tick) {
        UUID id = player.getUniqueId();
        Ride ride = rides.get(id);
        if (ride == null || ride.item == null || !ride.boat.equals(player.getVehicle())) return null;
        Item item = ride.item;
        ride.item = null;
        player.getInventory().setItem(0, null);
        Location position = ride.boat.getLocation();
        Vector heading = position.getDirection().setY(0).normalize();
        switch (item) {
            case BOOST -> ride.boat.setVelocity(ride.boat.getVelocity().add(heading.multiply(settings.boostSpeed())));
            case GUST -> {
                world.spawnParticle(Particle.GUST_EMITTER_SMALL, position, 3, 1, 0.3, 1, 0);
                rides.values().stream().filter(other -> other != ride).forEach(other -> {
                    Location nearby = other.boat.getLocation();
                    Vector away = nearby.toVector().subtract(position.toVector()).setY(0);
                    double distance = away.lengthSquared();
                    if (distance > 0.001 && distance <= settings.gustRadius() * settings.gustRadius()) {
                        other.boat.setVelocity(other.boat.getVelocity().add(away.normalize().multiply(settings.gustSpeed())));
                    }
                });
            }
            case SLOW -> traps.add(new SlowTrap(id, position.subtract(heading.multiply(1.8)), tick + settings.slowTicks()));
        }
        return item;
    }

    void tick(long tick) {
        traps.removeIf(trap -> {
            if (tick >= trap.expires()) return true;
            if (tick % 5 == 0) world.spawnParticle(Particle.ITEM_SLIME, trap.position().clone().add(0, 0.3, 0), 3, 0.35, 0, 0.35, 0);
            for (var entry : rides.entrySet()) {
                var boat = entry.getValue().boat;
                if (!entry.getKey().equals(trap.owner()) && boat.getLocation().distanceSquared(trap.position()) < 1.6) {
                    boat.setVelocity(boat.getVelocity().multiply(settings.slowMultiplier()));
                    return true;
                }
            }
            return false;
        });
    }

    void remove(UUID player) {
        Ride ride = rides.remove(player);
        if (ride != null) {
            drivers.remove(ride.boat);
            ride.boat.remove();
        }
    }

    void reset() {
        List.copyOf(rides.keySet()).forEach(this::remove);
        traps.clear();
    }
}

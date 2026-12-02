package us.jcedeno.nexus.murdermystery;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;
import java.util.function.Predicate;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.inventory.ItemStack;

/** Owns every gold and detective bow display and only consumes one on a successful claim. */
final class MatchPickups {
    enum Type { GOLD, BOW }
    private record Drop(Type type, Location location, ItemDisplay display) {}

    private final MansionProps props;
    private final List<Drop> drops = new ArrayList<>();
    private final Map<Location, Drop> gold = new LinkedHashMap<>();
    private final RandomGenerator random;
    private List<Location> sites = List.of();

    MatchPickups(MansionProps props, RandomGenerator random) {
        this.props = props;
        this.random = random;
    }

    void sites(List<Location> locations) {
        sites = locations;
    }

    void spawnGold() {
        var available = new ArrayList<>(sites.stream().filter(site -> !gold.containsKey(site)).toList());
        if (available.isEmpty()) {
            return;
        }
        Collections.shuffle(available, random);
        Location site = available.getFirst();
        var drop = spawn(Type.GOLD, site, new ItemStack(Material.GOLD_INGOT), false);
        gold.put(site, drop);
    }

    void dropBow(Location at, ItemStack bow) {
        spawn(Type.BOW, at, bow, true);
    }

    private Drop spawn(Type type, Location at, ItemStack item, boolean glowing) {
        var drop = new Drop(type, at, props.display(at.clone().add(0, 0.35, 0), item, 0.85f, glowing));
        drops.add(drop);
        return drop;
    }

    void collect(Location at, Predicate<Type> claim) {
        for (Iterator<Drop> it = drops.iterator(); it.hasNext();) {
            Drop drop = it.next();
            if (!at.getWorld().equals(drop.location.getWorld()) || at.distanceSquared(drop.location) > 0.9 * 0.9
                || !claim.test(drop.type)) {
                continue;
            }
            drop.display.remove();
            it.remove();
            if (drop.type == Type.GOLD) {
                gold.remove(drop.location);
            }
        }
    }

    long bowCount() {
        return drops.size() - gold.size();
    }

    Location nearestBow(Location at) {
        return drops.stream().filter(drop -> drop.type == Type.BOW && at.getWorld().equals(drop.location.getWorld()))
            .min(java.util.Comparator.comparingDouble(drop -> at.distanceSquared(drop.location))).map(Drop::location)
            .orElse(null);
    }

    void clear() {
        drops.forEach(drop -> drop.display.remove());
        drops.clear();
        gold.clear();
    }
}

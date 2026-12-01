package us.jcedeno.nexus.game.world;

import java.util.List;
import org.bukkit.Location;

/** Ready-to-use arena positions. Spawn and center locations stand one block above the floor. */
public record Arena(Location center, List<Location> spawns, List<Location> chests) {
    public Arena {
        center = center.clone();
        spawns = copy(spawns);
        chests = copy(chests);
    }
    @Override public Location center() { return center.clone(); }
    @Override public List<Location> spawns() { return copy(spawns); }
    @Override public List<Location> chests() { return copy(chests); }
    private static List<Location> copy(List<Location> points) { return points.stream().map(Location::clone).toList(); }
}

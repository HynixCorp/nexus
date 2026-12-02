package us.jcedeno.nexus.buildbattle;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.WeatherType;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Display;
import us.jcedeno.nexus.buildbattle.PlotBounds.Cell;

/** The editable area and the changes that can be cleared without scanning the arena. */
final class Plot {
    static final Material FLOOR = Material.SMOOTH_QUARTZ;
    static final long DAY = 6000;

    final PlotBounds bounds;
    final List<UUID> owners;
    final Ratings ratings;
    final Set<Cell> changed = new LinkedHashSet<>();
    final Set<Cell> redstone = new HashSet<>();
    final Set<Cell> fluids = new HashSet<>();
    final List<Display> decorations = new ArrayList<>();
    long time = DAY;
    WeatherType weather = WeatherType.CLEAR;
    Particle particles;
    Material floor = FLOOR;
    boolean busy;

    Plot(PlotBounds bounds, List<UUID> owners) {
        this.bounds = bounds;
        this.owners = List.copyOf(owners);
        ratings = new Ratings(owners);
    }

    boolean allows(Block block, World world) {
        return !busy && world.equals(block.getWorld()) && bounds.edit(Cell.of(block));
    }

    boolean submitted() {
        return !changed.isEmpty() || !decorations.isEmpty() || floor != FLOOR || time != DAY
            || weather != WeatherType.CLEAR || particles != null;
    }

    Location spawn(World world, boolean overview) {
        if (overview) {
            double diagonalToCenter = (bounds.size() - 1) / Math.sqrt(2);
            float pitch = (float) Math.toDegrees(Math.atan2(bounds.height() + 2.5, diagonalToCenter));
            return new Location(world, bounds.minX() + .5, bounds.topY() + 2,
                bounds.minZ() + .5, -45, pitch);
        }
        return new Location(world, bounds.minX() + bounds.size() / 2 + .5, bounds.floorY() + 1,
            bounds.minZ() + bounds.size() / 2 + .5);
    }

    void record(Cell cell, boolean occupied, boolean isRedstone, boolean fluid) {
        if (occupied) changed.add(cell);
        else changed.remove(cell);
        update(redstone, cell, isRedstone);
        update(fluids, cell, fluid);
    }

    private static void update(Set<Cell> cells, Cell cell, boolean present) {
        if (present) cells.add(cell);
        else cells.remove(cell);
    }
}

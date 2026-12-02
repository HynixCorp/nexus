package us.jcedeno.nexus.pillars;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import us.jcedeno.nexus.game.world.ChunkLoadQueue.Position;

/** Immutable ring plan used by both parallel chunk generation and spawn assignment. */
final class Ring extends ChunkGenerator {
    record Seat(int x, int z) {}
    private final List<Seat> seats = new ArrayList<>();
    private final int top, bottom;
    final int radius;

    Ring(PillarsRules rules) {
        top = rules.top();
        bottom = top - rules.height() + 1;
        radius = (int) Math.ceil(rules.spacing() / (2 * Math.sin(Math.PI / rules.seats())));
        for (int i = 0; i < rules.seats(); i++) {
            double angle = 2 * Math.PI * i / rules.seats();
            seats.add(new Seat((int) Math.round(radius * Math.cos(angle)), (int) Math.round(radius * Math.sin(angle))));
        }
    }

    @Override public void generateNoise(WorldInfo world, Random random, int cx, int cz, ChunkData data) {
        for (Seat seat : seats) {
            for (int x = seat.x - 1; x <= seat.x + 1; x++) {
                for (int z = seat.z - 1; z <= seat.z + 1; z++) {
                    if ((x >> 4) != cx || (z >> 4) != cz) continue;
                    data.setRegion(x & 15, bottom, z & 15, (x & 15) + 1, top, (z & 15) + 1, Material.BEDROCK);
                    data.setBlock(x & 15, top, z & 15, Material.QUARTZ_PILLAR);
                }
            }
        }
    }

    @Override public Location getFixedSpawnLocation(World world, Random random) { return spawn(world, 0, 1); }

    Location spawn(World world, int index, int players) {
        Seat seat = seats.get(index * seats.size() / players);
        return new Location(world, seat.x + 0.5, top + 1, seat.z + 0.5,
            (float) Math.toDegrees(Math.atan2(seat.x, -seat.z)), 0);
    }

    List<Position> chunks() {
        var positions = new java.util.LinkedHashSet<Position>();
        positions.add(new Position(0, 0));
        for (Seat seat : seats) {
            for (int x : List.of(-1, 1)) for (int z : List.of(-1, 1))
                positions.add(new Position((seat.x + x) >> 4, (seat.z + z) >> 4));
        }
        return List.copyOf(positions);
    }

    boolean foundation(int x, int y, int z) {
        return y >= bottom && y <= top && seats.stream().anyMatch(s -> Math.abs(x - s.x) <= 1 && Math.abs(z - s.z) <= 1);
    }
}

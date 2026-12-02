package us.jcedeno.nexus.arcade;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.util.Vector;

/** Advances visible wall masks down a short runway and pushes players who hit a solid cell. */
final class HoleInTheWall extends Microgame {
    private final int halfWidth;
    private final Material floor;
    private final Material wallMaterial;
    private final List<List<String>> masks;
    private final int wallLimit;
    private final int initialInterval;
    private final int minimumInterval;
    private final int speedup;
    private final int pause;
    private final double push;
    private final List<BlockDisplay> wall = new ArrayList<>();
    private final Set<UUID> tested = new HashSet<>();
    private WallShape shape;
    private long next;
    private int number;
    private int z;

    HoleInTheWall(ArcadeMatch match, Random random) {
        super(match, ArcadeSettings.Mode.HOLEINTHEWALL, random);
        var settings = match.settings;
        int width = settings.integer("arcade.holeinthewall.runway-width", 5, Math.min(23, 2 * radius - 1));
        if (width % 2 == 0) {
            throw new IllegalArgumentException("Hole in the Wall runway width must be odd");
        }
        halfWidth = width / 2;
        floor = settings.material("arcade.holeinthewall.floor", true);
        wallMaterial = settings.material("arcade.holeinthewall.wall-material", true);
        masks = settings.list("arcade.holeinthewall.shapes").stream().map(mask -> WallShape.parse(mask, width)).toList();
        wallLimit = settings.integer("arcade.holeinthewall.walls", 1, 30);
        initialInterval = settings.integer("arcade.holeinthewall.start-interval-ticks", 1, 20);
        minimumInterval = settings.integer("arcade.holeinthewall.minimum-interval-ticks", 1, initialInterval);
        speedup = settings.integer("arcade.holeinthewall.walls-per-speedup", 1, 20);
        pause = settings.integer("arcade.holeinthewall.pause-ticks", 5, 100);
        push = settings.decimal("arcade.holeinthewall.push-speed", 0.2, 3);
    }

    @Override void build() {
        floor(floor, halfWidth, -radius, 0);
    }

    @Override void start() {
        int width = 2 * halfWidth + 1;
        var players = players();
        for (int i = 0; i < players.size(); i++) {
            match.spawn(players.get(i), arena.feet(i % width - halfWidth, -radius + 2 + i / width));
        }
        announce("instructions");
        next = pause;
    }

    @Override void play() {
        if (tick < next) {
            return;
        }
        if (wall.isEmpty() && number < wallLimit) {
            startWall();
        } else if (wall.isEmpty()) {
            finish(best(active));
            return;
        } else {
            int previous = z--;
            for (BlockDisplay display : wall) {
                display.teleport(display.getLocation().subtract(0, 0, 1));
            }
            for (var player : players()) {
                var box = player.getBoundingBox();
                if (box.getMinZ() <= previous && box.getMaxZ() >= z && tested.add(player.getUniqueId())) {
                    if (shape.fits(box, arena.floorY(), halfWidth)) {
                        performance.merge(player.getUniqueId(), 1, Integer::sum);
                        stat(player.getUniqueId(), "walls_passed");
                        player.playSound(player, Sound.BLOCK_NOTE_BLOCK_PLING, 0.7f, 1.3f);
                    } else {
                        player.setVelocity(new Vector(0, 0.24, -push));
                        tell(player, "hit");
                    }
                }
            }
            if (z < -radius) {
                wall.forEach(arena::remove);
                wall.clear();
                next = tick + pause;
                return;
            }
        }
        next = tick + interval();
    }

    private void startWall() {
        number++;
        z = radius;
        tested.clear();
        var rows = masks.get(random.nextInt(masks.size()));
        int width = rows.getFirst().length();
        shape = new WallShape(rows, random.nextInt(2 * halfWidth + 2 - width) - halfWidth);
        announce("incoming", ArcadeMatch.number("wall", number));
        for (int x = -halfWidth; x <= halfWidth; x++) {
            for (int y = 0; y < WallShape.HEIGHT; y++) {
                if (!shape.open(x, y)) {
                    var at = arena.feet(x, z).add(-0.5, y, -0.5);
                    wall.add(arena.spawn(at, BlockDisplay.class, display -> {
                        display.setBlock(wallMaterial.createBlockData());
                        display.setTeleportDuration(interval());
                    }));
                }
            }
        }
    }

    private int interval() {
        return RoundRules.accelerate(initialInterval, minimumInterval, 1, (number - 1) / speedup);
    }

    @Override void checkOutcome() {
        if (active.size() <= 1) {
            finish(active);
        }
    }
}

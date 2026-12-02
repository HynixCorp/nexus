package us.jcedeno.nexus.arcade;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.arcade.ArcadeArena.Cell;

/** A procedural parkour race whose platforms disappear behind the advancing dragon. */
final class DragonEscape extends Microgame {
    private final Material platform;
    private final Material finishDeck;
    private final long headStart;
    private final int interval;
    private final int gap;
    private final Map<Integer, List<Cell>> columns = new LinkedHashMap<>();
    private int chase;
    private int finish;
    private EnderDragon dragon;

    DragonEscape(ArcadeMatch match, Random random) {
        super(match, ArcadeSettings.Mode.DRAGONESCAPE, random);
        var settings = match.settings;
        platform = settings.material("arcade.dragonescape.platform", true);
        finishDeck = settings.material("arcade.dragonescape.finish", true);
        headStart = settings.ticks("arcade.dragonescape.head-start-seconds", 1, 60);
        interval = settings.integer("arcade.dragonescape.chase-ticks-per-block", 4, 40);
        gap = settings.integer("arcade.dragonescape.gap-width", 1, 2);
    }

    @Override void build() {
        floor(platform, 6, -radius, -radius + 4);
        finish = radius - 4;
        int center = 0;
        int y = 0;
        for (int z = -radius + 5 + gap; z < finish - gap; z += 4 + gap) {
            center = Math.clamp(center + random.nextInt(-2, 3), -5, 5);
            y = random.nextBoolean() ? 0 : 1;
            for (int x = center - 2; x <= center + 2; x++) {
                for (int column = z; column < Math.min(finish - gap, z + 4); column++) {
                    layout.put(new Cell(x, y, column), platform);
                }
            }
        }
        // Keep the final gap no wider than the earlier jumps even when the stride leaves a remainder.
        int last = layout.keySet().stream().mapToInt(Cell::z).max().orElseThrow();
        for (int x = center - 2; x <= center + 2; x++) {
            for (int z = last + 1; z < finish - gap; z++) {
                layout.put(new Cell(x, y, z), platform);
            }
        }
        floor(finishDeck, 7, finish, radius);
        layout.keySet().forEach(cell -> columns.computeIfAbsent(cell.z(), ignored -> new ArrayList<>()).add(cell));
    }

    @Override void start() {
        var players = players();
        for (int i = 0; i < players.size(); i++) {
            var player = players.get(i);
            match.spawn(player, arena.feet(i % 13 - 6, -radius + 1 + i / 13));
            player.setCollidable(false);
        }
        chase = -radius - 3;
        dragon = arena.spawn(arena.feet(0, chase).add(0, 5, 0), EnderDragon.class, display -> {
            display.setAI(false);
            display.setGravity(false);
            display.setSilent(true);
            display.setPhase(EnderDragon.Phase.HOVER);
        });
        announce("instructions", ArcadeMatch.number("seconds", headStart / 20));
    }

    @Override void play() {
        for (Player player : players()) {
            int distance = player.getLocation().getBlockZ() + radius;
            performance.merge(player.getUniqueId(), distance, Math::max);
        }
        var finishers = players().stream().filter(player -> {
            var at = player.getLocation();
            return at.getBlockZ() >= finish && at.getBlockZ() <= radius && Math.abs(at.getBlockX()) <= 7
                && at.getY() >= arena.floorY() + 0.9;
        }).toList();
        if (!finishers.isEmpty()) {
            finishers.forEach(player -> stat(player.getUniqueId(), "finishes"));
            finish(finishers.stream().map(Player::getUniqueId).toList());
        } else if (tick >= headStart && (tick - headStart) % interval == 0) {
            chase++;
            var at = arena.feet(0, chase);
            dragon.teleport(at.clone().add(0, 5, 0));
            if (tick == headStart) {
                announce("released");
                arena.world().playSound(at, Sound.ENTITY_ENDER_DRAGON_GROWL, 1.2f, 1.1f);
            }
            var destroyed = columns.get(chase);
            if (destroyed != null) {
                for (Cell cell : destroyed) {
                    arena.block(cell, Material.AIR);
                }
                arena.world().spawnParticle(Particle.POOF, at, 8, 3, 0.3, 0.4);
            }
            players().stream().filter(player -> player.getLocation().getBlockZ() <= chase).forEach(this::eliminated);
            if (chase >= radius) {
                finish(List.of());
            }
        }
    }

    @Override void checkOutcome() {
        if (active.isEmpty()) {
            finish(active);
        }
    }

    @Override void leaving(UUID id) {
        match.online(id).ifPresent(player -> player.setCollidable(true));
    }

    @Override void close() {
        active.forEach(this::leaving);
    }
}

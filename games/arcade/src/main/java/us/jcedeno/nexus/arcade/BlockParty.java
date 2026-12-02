package us.jcedeno.nexus.arcade;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.arcade.ArcadeArena.Cell;

/** Timed colour calls, disappearing tiles and a collectible rescue powerup. */
final class BlockParty extends Microgame {
    private final List<Material> colors;
    private final int width;
    private final int rounds;
    private final int initial;
    private final int minimum;
    private final int speedup;
    private final int dropTicks;
    private final int powerupEvery;
    private final int speedTicks;
    private final String song;
    private final Set<UUID> rescues = new LinkedHashSet<>();
    private final Set<UUID> unsafe = new LinkedHashSet<>();
    private final List<BlockDisplay> lights = new ArrayList<>();
    private Map<Cell, Material> pattern;
    private Material target;
    private ItemDisplay powerup;
    private int number;
    private boolean speedPowerup;
    private long deadline;
    private boolean dropped;

    BlockParty(ArcadeMatch match, Random random) {
        super(match, ArcadeSettings.Mode.BLOCKPARTY, random);
        var settings = match.settings;
        colors = settings.palette("arcade.blockparty.colors", true);
        width = settings.integer("arcade.blockparty.tile-width", 1, 4);
        int tilesPerSide = (2 * radius + width) / width;
        if (colors.size() < 2 || colors.size() > tilesPerSide * tilesPerSide) {
            throw new IllegalArgumentException("Block Party needs at least two colors and at least one tile per color");
        }
        rounds = settings.integer("arcade.blockparty.rounds", 1, 30);
        initial = settings.integer("arcade.blockparty.initial-ticks", 20, 400);
        minimum = settings.integer("arcade.blockparty.minimum-ticks", 10, initial);
        speedup = settings.integer("arcade.blockparty.speedup-ticks", 0, 100);
        dropTicks = settings.integer("arcade.blockparty.drop-ticks", 10, 100);
        powerupEvery = settings.integer("arcade.blockparty.powerup-every", 0, 30);
        speedTicks = settings.integer("arcade.blockparty.powerup-speed-ticks", 5, 200);
        song = net.kyori.adventure.key.Key.key(settings.value("arcade.blockparty.song")).asString();
    }

    @Override void build() {
        pattern = pattern(radius, width, colors, random);
        layout.putAll(pattern);
    }

    static Map<Cell, Material> pattern(int radius, int width, List<Material> palette, Random random) {
        var pattern = new LinkedHashMap<Cell, Material>();
        var bag = new ArrayList<>(palette);
        int next = bag.size();
        for (int x = -radius; x <= radius; x += width) {
            for (int z = -radius; z <= radius; z += width) {
                if (next == bag.size()) {
                    Collections.shuffle(bag, random);
                    next = 0;
                }
                Material color = bag.get(next++);
                for (int dx = 0; dx < width && x + dx <= radius; dx++) {
                    for (int dz = 0; dz < width && z + dz <= radius; dz++) {
                        pattern.put(new Cell(x + dx, 0, z + dz), color);
                    }
                }
            }
        }
        return pattern;
    }

    @Override void start() {
        var players = players();
        for (int i = 0; i < players.size(); i++) {
            int ring = radius - 2;
            double angle = 2 * Math.PI * i / players.size();
            match.spawn(players.get(i), inward((int) Math.round(ring * Math.cos(angle)),
                (int) Math.round(ring * Math.sin(angle))));
        }
        for (int x : new int[]{-radius, radius}) {
            for (int z : new int[]{-radius, radius}) {
                lights.add(arena.spawn(arena.feet(x, z).add(-0.5, 4, -0.5), BlockDisplay.class, display ->
                    display.setBrightness(new Display.Brightness(15, 15))));
            }
        }
        call();
    }

    private void call() {
        dropped = false;
        number++;
        target = colors.get(random.nextInt(colors.size()));
        deadline = tick + RoundRules.accelerate(initial, minimum, speedup, number - 1);
        var color = Placeholder.component("color", Component.translatable(target.translationKey()));
        announce("call", color, ArcadeMatch.number("round", number));
        lights.forEach(light -> light.setBlock(target.createBlockData()));
        for (Player player : players()) {
            var sample = ItemStack.of(target);
            sample.editMeta(meta -> meta.displayName(match.text(player, "blockparty.sample", color)));
            player.getInventory().setItem(0, sample);
        }
        for (Player viewer : match.plugin.getServer().getOnlinePlayers()) {
            viewer.playSound(viewer, song, SoundCategory.RECORDS, 0.6f, 1f);
        }
        if (powerupEvery > 0 && number % powerupEvery == 0) {
            speedPowerup = number / powerupEvery % 2 == 0;
            Material pickup = speedPowerup ? Material.SUGAR : Material.FEATHER;
            powerup = arena.spawn(arena.feet(0, 0).add(0, 0.4, 0), ItemDisplay.class,
                display -> display.setItemStack(ItemStack.of(pickup)));
        }
    }

    @Override void play() {
        if (!dropped && powerup != null) {
            for (Player player : players()) {
                if (player.getLocation().distanceSquared(powerup.getLocation()) > 1.3) {
                    continue;
                }
                if (speedPowerup) {
                    player.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, speedTicks, 1, false, false, false));
                    tell(player, "speed-found");
                } else if (rescues.add(player.getUniqueId())) {
                    tell(player, "rescue-found");
                } else {
                    continue;
                }
                removePowerup();
                break;
            }
        }
        if (tick < deadline) {
            if (!dropped && tick % 10 == 0) {
                var color = Placeholder.component("color", Component.translatable(target.translationKey()));
                players().forEach(player -> action(player, "timer", color,
                    ArcadeMatch.number("seconds", (deadline - tick + 19) / 20)));
            }
            return;
        }
        if (!dropped) {
            drop();
        } else {
            for (Player player : players()) {
                if (unsafe.contains(player.getUniqueId())) {
                    eliminated(player);
                }
            }
            unsafe.clear();
            for (UUID id : active) {
                stat(id, "rounds_survived");
                performance.merge(id, 1, Integer::sum);
            }
            if (active.size() <= 1 || number >= rounds) {
                finish(best(active));
            } else {
                pattern = pattern(radius, width, colors, random);
                pattern.forEach(arena::block);
                call();
            }
        }
    }

    private void drop() {
        dropped = true;
        deadline = tick + dropTicks;
        stopMusic();
        removePowerup();
        for (Player player : players()) {
            player.playSound(player, Sound.BLOCK_NOTE_BLOCK_BASS, 0.9f, 0.7f);
            var location = player.getLocation();
            var cell = new Cell(location.getBlockX(), 0, location.getBlockZ());
            if (pattern.get(cell) == target) {
                continue;
            }
            UUID id = player.getUniqueId();
            if (rescues.remove(id)) {
                Cell safe = pattern.entrySet().stream().filter(entry -> entry.getValue() == target)
                    .min(java.util.Comparator.comparingDouble(entry ->
                        arena.feet(entry.getKey().x(), entry.getKey().z()).distanceSquared(location)))
                    .orElseThrow().getKey();
                player.teleport(arena.feet(safe.x(), safe.z()));
                tell(player, "rescue-used");
            } else {
                unsafe.add(id);
            }
        }
        pattern.forEach((cell, color) -> {
            if (color != target) {
                arena.block(cell, Material.AIR);
            }
        });
    }

    private void removePowerup() {
        if (powerup != null) {
            arena.remove(powerup);
            powerup = null;
        }
    }

    private void stopMusic() {
        match.plugin.getServer().getOnlinePlayers().forEach(player -> player.stopSound(song, SoundCategory.RECORDS));
    }

    @Override void checkOutcome() {
        if (!dropped && active.size() <= 1) {
            finish(active);
        }
    }

    @Override void close() {
        stopMusic();
    }
}

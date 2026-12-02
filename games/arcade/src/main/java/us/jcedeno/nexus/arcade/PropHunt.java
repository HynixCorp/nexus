package us.jcedeno.nexus.arcade;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.arcade.ArcadeArena.Cell;

/** Display-entity disguises, timed seeker release, and hider taunts and movement abilities. */
final class PropHunt extends Microgame {
    private final int release;
    private final long duration;
    private final int ratio;
    private final double reach;
    private final int seekCooldown;
    private final long tauntCooldown;
    private final int tauntPoints;
    private final int maxTaunts;
    private final long sprintCooldown;
    private final int sprintTicks;
    private final int spacing;
    private final Material floor;
    private final Material cover;
    private final List<Disguise.Prop> props = new ArrayList<>();
    private final List<Cell> decorations = new ArrayList<>();
    private final Set<UUID> seekers = new LinkedHashSet<>();
    private final Map<UUID, Disguise> disguises = new LinkedHashMap<>();
    private final Map<UUID, Long> nextSeek = new HashMap<>();
    private final Map<UUID, Long> nextTaunt = new HashMap<>();
    private final Map<UUID, Long> nextSprint = new HashMap<>();
    private final Map<UUID, Integer> taunts = new HashMap<>();

    PropHunt(ArcadeMatch match, Random random) {
        super(match, ArcadeSettings.Mode.PROPHUNT, random);
        var settings = match.settings;
        release = (int) settings.ticks("arcade.prophunt.hide-seconds", 1, 120);
        duration = settings.ticks("arcade.prophunt.hunt-seconds", 2, 600);
        ratio = settings.integer("arcade.prophunt.seeker-player-ratio", 2, 24);
        reach = settings.decimal("arcade.prophunt.seek-reach", 2, 16);
        seekCooldown = settings.integer("arcade.prophunt.seek-cooldown-ticks", 2, 100);
        tauntCooldown = settings.ticks("arcade.prophunt.taunt-cooldown-seconds", 1, 120);
        tauntPoints = settings.integer("arcade.prophunt.taunt-points", 0, 10);
        maxTaunts = settings.integer("arcade.prophunt.scored-taunts", 0, 10);
        sprintCooldown = settings.ticks("arcade.prophunt.sprint-cooldown-seconds", 1, 120);
        sprintTicks = settings.integer("arcade.prophunt.sprint-ticks", 5, 200);
        spacing = settings.integer("arcade.prophunt.prop-spacing", 3, 8);
        floor = settings.material("arcade.prophunt.floor", true);
        cover = settings.material("arcade.prophunt.cover", true);
        settings.palette("arcade.prophunt.block-props", true).forEach(block -> props.add(new Disguise.Prop(block, true)));
        settings.palette("arcade.prophunt.item-props", false).forEach(item -> props.add(new Disguise.Prop(item, false)));
    }

    @Override void build() {
        floor(floor, radius, -radius, radius);
        walls(cover, 3);
        for (int x = -radius + 2; x <= radius - 2; x += spacing) {
            for (int z = -radius + 4; z <= radius - 4; z += spacing) {
                if (Math.abs(x) > 2) {
                    decorations.add(new Cell(x, 1, z));
                    if (random.nextBoolean()) {
                        layout.put(new Cell(x, 1, z - 1), cover);
                        layout.put(new Cell(x, 2, z - 1), cover);
                    }
                }
            }
        }
    }

    @Override void start() {
        for (int i = 0; i < decorations.size(); i++) {
            Cell cell = decorations.get(i);
            props.get(i % props.size()).spawn(arena, arena.feet(cell.x(), cell.z()));
        }
        var shuffled = new ArrayList<>(players());
        Collections.shuffle(shuffled, random);
        int count = RoundRules.minoritySize(shuffled.size(), ratio);
        for (int i = 0; i < shuffled.size(); i++) {
            Player player = shuffled.get(i);
            UUID id = player.getUniqueId();
            int x = i % (radius * 2 - 3) - radius + 2;
            if (i < count) {
                seekers.add(id);
                match.spawn(player, inward(x, -radius + 2));
                player.getInventory().setItem(0, item(player, Material.SPYGLASS, "seek-tool"));
                tell(player, "seeker");
            } else {
                match.spawn(player, inward(x, radius - 2 - i / (radius * 2 - 3)));
                var disguise = new Disguise(props.get(random.nextInt(props.size())), arena, player.getLocation());
                disguises.put(id, disguise);
                player.setCollidable(false);
                player.getInventory().setItem(0, item(player, Material.TRIPWIRE_HOOK, "lock-tool"));
                player.getInventory().setItem(1, item(player, Material.BELL, "taunt-tool"));
                player.getInventory().setItem(2, item(player, Material.FEATHER, "sprint-tool"));
                tell(player, "hider");
            }
        }
        match.plugin.getServer().getOnlinePlayers().forEach(this::viewer);
    }

    @Override void play() {
        if (tick % 2 == 0) {
            disguises.forEach((id, disguise) -> match.online(id).ifPresent(player -> disguise.follow(player.getLocation())));
        }
        if (tick == release) {
            for (Player player : players()) {
                player.playSound(player, Sound.BLOCK_BELL_USE, 1f, 1f);
            }
            announce("released");
        }
        if (tick % 20 == 0) {
            long seconds = ((tick < release ? release : release + duration) - tick + 19) / 20;
            for (Player player : players()) {
                action(player, tick < release ? "hiding" : "hunting", ArcadeMatch.number("seconds", seconds),
                    ArcadeMatch.number("count", disguises.size()));
            }
        }
    }

    @Override boolean canWait(Player player) {
        UUID id = player.getUniqueId();
        var disguise = disguises.get(id);
        return (seekers.contains(id) && tick < release) || (disguise != null && disguise.locked());
    }

    @Override void move(PlayerMoveEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        var disguise = disguises.get(id);
        if (canWait(event.getPlayer()) && event.hasChangedPosition()) {
            var next = disguise == null ? event.getFrom().clone() : disguise.location(event.getFrom());
            next.setYaw(event.getTo().getYaw());
            next.setPitch(event.getTo().getPitch());
            event.setTo(next);
        }
    }

    @Override void use(Player player, PlayerInteractEvent event) {
        if (seekers.contains(player.getUniqueId())) {
            if (event.getAction().isLeftClick() || event.getAction().isRightClick()) {
                seek(player);
            }
        } else if (event.getAction().isRightClick() && event.getItem() != null) {
            switch (event.getItem().getType()) {
                case TRIPWIRE_HOOK -> lock(player);
                case BELL -> taunt(player);
                case FEATHER -> sprint(player);
                default -> { }
            }
        }
    }

    private void seek(Player player) {
        if (tick < release || !takeCooldown(player, nextSeek, seekCooldown, false)) {
            return;
        }
        var targets = disguises.entrySet().stream()
            .map(entry -> new ArenaAim.Target<>(entry.getKey(), entry.getValue().bounds())).toList();
        ArenaAim.display(player.getEyeLocation(), reach, targets).flatMap(match::online).ifPresent(victim -> {
            UUID id = victim.getUniqueId();
            death(victim, player, true);
            active.remove(id);
            leaving(id);
            stat(player.getUniqueId(), "seeker_kills");
            performance.merge(player.getUniqueId(), 1, Integer::sum);
            match.spectate(victim);
            announce("found", ArcadeMatch.name(victim.getName()));
            checkOutcome();
        });
    }

    private void lock(Player player) {
        var disguise = disguises.get(player.getUniqueId());
        if (disguise.locked()) {
            disguise.unlock();
            tell(player, "unlocked");
            return;
        }
        var snapped = Disguise.snap(player.getLocation());
        var bounds = disguise.prop.bounds(snapped);
        boolean occupied = decorations.contains(new Cell(snapped.getBlockX(), 1, snapped.getBlockZ()))
            || disguises.values().stream().anyMatch(other -> other != disguise && other.bounds().overlaps(bounds));
        if (occupied || snapped.getBlockY() != arena.floorY() + 1 || !snapped.getBlock().getType().isAir()
            || !snapped.clone().add(0, 1, 0).getBlock().getType().isAir()
            || !snapped.clone().subtract(0, 1, 0).getBlock().getType().isSolid()) {
            tell(player, "lock-blocked");
            return;
        }
        if (player.teleport(snapped)) {
            disguise.lock(snapped);
            tell(player, "locked");
        }
    }

    private void taunt(Player player) {
        if (tick < release || !takeCooldown(player, nextTaunt, tauntCooldown, true)) {
            return;
        }
        var at = player.getLocation();
        arena.world().playSound(at, Sound.BLOCK_NOTE_BLOCK_COW_BELL, 1.5f, 1f);
        arena.world().spawnParticle(Particle.NOTE, at.add(0, 1.25, 0), 7, 0.2, 0.2, 0.2);
        UUID id = player.getUniqueId();
        stat(id, "taunts");
        int used = taunts.merge(id, 1, Integer::sum);
        if (match.mixed && used <= maxTaunts && tauntPoints > 0) {
            bonus.merge(id, tauntPoints, Integer::sum);
            tell(player, "taunted-points", ArcadeMatch.number("points", tauntPoints));
        } else {
            tell(player, "taunted");
        }
    }

    private void sprint(Player player) {
        var disguise = disguises.get(player.getUniqueId());
        if (disguise.locked()) {
            tell(player, "sprint-locked");
            return;
        }
        if (takeCooldown(player, nextSprint, sprintCooldown, true)) {
            player.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, sprintTicks, 1, false, false, false));
            tell(player, "sprinted");
        }
    }

    private boolean takeCooldown(Player player, Map<UUID, Long> uses, long duration, boolean feedback) {
        UUID id = player.getUniqueId();
        long left = uses.getOrDefault(id, 0L) - tick;
        if (left > 0) {
            if (feedback) {
                action(player, "cooldown", ArcadeMatch.number("seconds", (left + 19) / 20));
            }
            return false;
        }
        uses.put(id, tick + duration);
        return true;
    }

    @Override void viewer(Player viewer) {
        disguises.keySet().stream().filter(id -> !id.equals(viewer.getUniqueId()))
            .forEach(id -> match.online(id).ifPresent(player -> viewer.hidePlayer(match.plugin, player)));
    }

    @Override void leaving(UUID id) {
        var disguise = disguises.remove(id);
        if (disguise != null) {
            arena.remove(disguise.display);
            match.online(id).ifPresent(player -> {
                player.setCollidable(true);
                match.plugin.getServer().getOnlinePlayers().forEach(viewer -> viewer.showPlayer(match.plugin, player));
            });
        }
    }

    @Override void close() {
        List.copyOf(disguises.keySet()).forEach(this::leaving);
    }

    @Override void checkOutcome() {
        var activeSeekers = seekers.stream().filter(active::contains).toList();
        if (disguises.isEmpty() || activeSeekers.isEmpty() || tick >= release + duration) {
            var hidersWin = !disguises.isEmpty();
            var winners = hidersWin ? List.copyOf(disguises.keySet()) : activeSeekers;
            winners.forEach(id -> stat(id, hidersWin ? "hider_wins" : "seeker_wins"));
            finish(winners);
        }
    }
}
